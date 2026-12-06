"""Turn a book file into plain text chapters.

Supported: PDF, EPUB, TXT, Markdown, DOCX, HTML.
"""
from __future__ import annotations

import re
from dataclasses import dataclass
from pathlib import Path

SUPPORTED = {".pdf", ".epub", ".txt", ".text", ".md", ".markdown", ".docx", ".html", ".htm"}


@dataclass
class Chapter:
    title: str
    text: str


@dataclass
class Book:
    title: str
    author: str | None
    chapters: list[Chapter]


class UnsupportedFile(ValueError):
    pass


# ---------------------------------------------------------------- helpers

def _read_text_file(path: Path) -> str:
    raw = path.read_bytes()
    for enc in ("utf-8-sig", "utf-16", "cp1252", "latin-1"):
        try:
            text = raw.decode(enc)
            if enc == "utf-16" and not raw[:2] in (b"\xff\xfe", b"\xfe\xff"):
                continue
            return text
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def clean_text(text: str) -> str:
    text = text.replace("\r\n", "\n").replace("\r", "\n").replace("­", "")
    text = text.replace("ﬁ", "fi").replace("ﬂ", "fl")
    # Join words hyphenated across a line break: "won-\nderful" -> "wonderful"
    text = re.sub(r"(\w)-\n(\w)", r"\1\2", text)
    text = re.sub(r"[ \t ]+", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def _title_from_name(path: Path) -> str:
    return re.sub(r"[_-]+", " ", path.stem).strip() or "Untitled"


# ---------------------------------------------------------------- chapters

_HEADING_KW = re.compile(
    r"^(chapter|chap\.|part|book|prologue|epilogue|introduction|foreword|afterword|preface|interlude)\b",
    re.I,
)
_NUM_WORD = re.compile(
    r"\b(one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|"
    r"fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|[ivxlc]+)\b",
    re.I,
)


def _looks_like_heading(line: str) -> bool:
    t = line.strip()
    if not t or len(t) > 80:
        return False
    if re.match(r"^#{1,4}\s+\S", t):
        return True
    words = len(t.split())
    if words > 10:
        return False
    if _HEADING_KW.match(t) and t[0].isupper() and not re.search(r"[.,;!?\"”’]$", t):
        return bool(re.search(r"\d", t) or _NUM_WORD.search(t) or words <= 3)
    return False


def split_chapters(text: str, fallback_title: str, part_words: int = 5000) -> list[Chapter]:
    """Find chapter headings; if there are none, cut into ~30 minute parts."""
    lines = text.split("\n")
    heads = [i for i, ln in enumerate(lines) if _looks_like_heading(ln)]
    chapters: list[Chapter] = []
    if len(heads) >= 2:
        if heads[0] > 0:
            front = "\n".join(lines[: heads[0]]).strip()
            if len(front.split()) > 40:
                chapters.append(Chapter("Opening", front))
        for n, start in enumerate(heads):
            end = heads[n + 1] if n + 1 < len(heads) else len(lines)
            title = re.sub(r"^#{1,4}\s+", "", lines[start].strip())
            body = "\n".join(lines[start + 1 : end]).strip()
            if not body and chapters is not None and n + 1 < len(heads):
                # "CHAPTER 1" on one line and its name on the next heading line
                continue
            chapters.append(Chapter(title, body))
        chapters = [c for c in chapters if c.text.strip()]
        chapters = _tidy_headings(chapters)
        if chapters:
            return _split_long(chapters, part_words * 2)

    return _parts(text, fallback_title, part_words)


def _tidy_headings(chapters: list[Chapter]) -> list[Chapter]:
    """Fold "BOOK ONE"/"PART TWO" title pages into the next chapter, and a short
    subtitle line ("Max") into the chapter's name."""
    out: list[Chapter] = []
    carry = ""
    for c in chapters:
        body = c.text.strip()
        words = len(body.split())
        if words < 30 and re.match(r"(book|part|volume)\b", c.title, re.I):
            carry += f"{c.title}. {' '.join(body.split())}.\n\n" if body else f"{c.title}.\n\n"
            continue
        first, _, rest = body.partition("\n")
        if rest and len(first.split()) <= 4 and not re.search(r"[.,!?;:\"“”]", first):
            c = Chapter(f"{c.title.rstrip()}: {first.strip()}", rest.strip())
        if carry:
            c = Chapter(c.title, carry + c.text)
            carry = ""
        out.append(c)
    if carry and out:
        out[-1].text += "\n\n" + carry
    return out


def _parts(text: str, title: str, part_words: int) -> list[Chapter]:
    paras = [p for p in re.split(r"\n\s*\n", text) if p.strip()]
    if not paras:
        return []
    parts: list[Chapter] = []
    buf: list[str] = []
    count = 0
    for p in paras:
        buf.append(p)
        count += len(p.split())
        if count >= part_words:
            parts.append(Chapter(f"Part {len(parts) + 1}", "\n\n".join(buf)))
            buf, count = [], 0
    if buf:
        parts.append(Chapter(f"Part {len(parts) + 1}", "\n\n".join(buf)))
    if len(parts) == 1:
        parts[0].title = title
    return parts


def _split_long(chapters: list[Chapter], max_words: int) -> list[Chapter]:
    out: list[Chapter] = []
    for c in chapters:
        if len(c.text.split()) <= max_words:
            out.append(c)
            continue
        pieces = _parts(c.text, c.title, max_words // 2)
        for i, p in enumerate(pieces):
            out.append(Chapter(f"{c.title} ({i + 1})", p.text))
    return out


# ---------------------------------------------------------------- formats

_PAGE_NUM = re.compile(r"\s*(page\s*)?\d{1,4}\s*", re.I)


def _strip_page_furniture(page: str) -> str:
    """Remove running headers and page numbers.

    Books typically print "BOOK TITLE  12" or "CHAPTER ONE  13" at the top of
    each page. Read aloud, that would interrupt a sentence on every page.
    """
    lines = [ln for ln in page.split("\n")]
    while lines and not lines[0].strip():
        lines.pop(0)
    # header text followed by a page number: "UNMEASURED\n6"
    if len(lines) >= 2 and _PAGE_NUM.fullmatch(lines[1]) and len(lines[0].strip()) <= 60:
        lines = lines[2:]
    # page number first: "7\nPROLOGUE ..."
    elif lines and _PAGE_NUM.fullmatch(lines[0]):
        lines = lines[1:]
    # page number at the bottom, possibly under a running footer: "...\nCHAPTER ONE\n9"
    while lines and not lines[-1].strip():
        lines.pop()
    if lines and _PAGE_NUM.fullmatch(lines[-1]):
        lines.pop()
        if lines and len(lines[-1].strip()) <= 60 and (lines[-1].strip().isupper() or _looks_like_heading(lines[-1])):
            lines.pop()
    return "\n".join(lines)


def _rebuild_paragraphs(text: str) -> str:
    """PDF text has a line break at the end of every printed line. A line that
    ends a sentence and stops well short of the full width ends a paragraph."""
    lines = text.split("\n")
    lengths = sorted(len(ln) for ln in lines if len(ln.strip()) > 20)
    if not lengths:
        return text
    full = lengths[int(len(lengths) * 0.7)]
    out = []
    for ln in lines:
        out.append(ln)
        t = ln.rstrip()
        short = len(t) < full * 0.8
        if not t or _looks_like_heading(t) or (short and re.search(r"[.!?…:\"”’)*]$", t)):
            out.append("")
    return "\n".join(out)


def _pdf(path: Path, shown: Path) -> Book:
    from pypdf import PdfReader

    reader = PdfReader(str(path))
    pages = []
    for page in reader.pages:
        try:
            pages.append(page.extract_text() or "")
        except Exception:  # a single broken page should not sink the book
            pages.append("")
    cleaned = [_strip_page_furniture(pg) for pg in pages]
    text = clean_text(_rebuild_paragraphs("\n".join(cleaned)))
    if len(text.split()) < 20 and len(reader.pages) > 2:
        raise UnsupportedFile(
            "This PDF looks like scanned pictures of pages, so there is no text to read. "
            "Open it in the Narrato app on your phone, which can read scanned pages with OCR."
        )
    meta = reader.metadata or {}
    title = (getattr(meta, "title", None) or "").strip() or _title_from_name(shown)
    author = (getattr(meta, "author", None) or "").strip() or None
    return Book(title, author, split_chapters(text, title))


def _html_to_text(html: bytes | str) -> tuple[str | None, str]:
    from bs4 import BeautifulSoup

    soup = BeautifulSoup(html, "html.parser")
    for tag in soup(["script", "style", "nav", "aside"]):
        tag.decompose()
    heading = None
    for h in soup.find_all(["h1", "h2", "h3"]):
        t = h.get_text(" ", strip=True)
        if t:
            heading = t
            break
    for br in soup.find_all("br"):
        br.replace_with("\n")
    blocks = []
    for el in soup.find_all(["p", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "pre"]):
        if el.find(["p", "li"]):
            continue
        t = el.get_text(" ", strip=True)
        if t:
            blocks.append(t)
    text = "\n\n".join(blocks) if blocks else soup.get_text("\n")
    return heading, clean_text(text)


def _epub(path: Path, shown: Path) -> Book:
    import ebooklib
    from ebooklib import epub

    book = epub.read_epub(str(path), options={"ignore_ncx": False})

    def meta(name: str) -> str | None:
        vals = book.get_metadata("DC", name)
        return vals[0][0].strip() if vals and vals[0] and vals[0][0] else None

    title = meta("title") or _title_from_name(shown)
    author = meta("creator")

    # Titles from the table of contents, keyed by file name.
    toc_titles: dict[str, str] = {}

    def walk(items):
        for it in items:
            if isinstance(it, tuple):
                sec, children = it
                href = getattr(sec, "href", "") or ""
                if href and getattr(sec, "title", None):
                    toc_titles.setdefault(href.split("#")[0], sec.title)
                walk(children)
            else:
                href = getattr(it, "href", "") or ""
                if href and getattr(it, "title", None):
                    toc_titles.setdefault(href.split("#")[0], it.title)

    walk(book.toc)

    chapters: list[Chapter] = []
    carry = ""
    for idref, _linear in book.spine:
        item = book.get_item_with_id(idref)
        if item is None or item.get_type() != ebooklib.ITEM_DOCUMENT:
            continue
        heading, text = _html_to_text(item.get_content())
        if not text:
            continue
        name = toc_titles.get(item.get_name()) or heading
        if len(text.split()) < 120 and not name:
            carry += text + "\n\n"  # cover, copyright page etc.: fold into the next
            continue
        chapters.append(Chapter(name or f"Section {len(chapters) + 1}", (carry + text).strip()))
        carry = ""
    if carry and chapters:
        chapters[-1].text += "\n\n" + carry.strip()
    elif carry:
        chapters.append(Chapter(title, carry.strip()))
    return Book(title, author, _split_long(chapters, 10000))


def _docx(path: Path, shown: Path) -> Book:
    import docx

    d = docx.Document(str(path))
    lines = []
    for p in d.paragraphs:
        t = p.text.strip()
        if not t:
            continue
        style = (p.style.name or "").lower() if p.style is not None else ""
        lines.append(f"# {t}" if style.startswith("heading") or style == "title" else t)
    text = clean_text("\n\n".join(lines))
    title = (d.core_properties.title or "").strip() or _title_from_name(shown)
    author = (d.core_properties.author or "").strip() or None
    if author == "python-docx":
        author = None
    return Book(title, author, split_chapters(text, title))


def load_book(path: Path, name: str | None = None) -> Book:
    shown = Path(name) if name else path
    ext = path.suffix.lower()
    if ext not in SUPPORTED:
        raise UnsupportedFile(
            f"Can't read {ext or 'this'} files yet. Send a PDF, EPUB, TXT, DOCX, Markdown or HTML file."
        )
    if ext == ".pdf":
        book = _pdf(path, shown)
    elif ext == ".epub":
        book = _epub(path, shown)
    elif ext == ".docx":
        book = _docx(path, shown)
    elif ext in (".html", ".htm"):
        heading, text = _html_to_text(path.read_bytes())
        title = heading or _title_from_name(shown)
        book = Book(title, None, split_chapters(text, title))
    else:
        text = clean_text(_read_text_file(path))
        title = _title_from_name(shown)
        book = Book(title, None, split_chapters(text, title))
    if not book.chapters or not any(c.text.strip() for c in book.chapters):
        raise UnsupportedFile("Couldn't find any readable text in that file.")
    return book
