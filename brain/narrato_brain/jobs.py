"""The book queue: one book at a time, saved to disk so it survives restarts."""
from __future__ import annotations

import json
import re
import shutil
import threading
import time
import traceback
import uuid
from pathlib import Path

from .audio import Mp3Writer, id3_tag
from .extract import load_book
from .characters import Attributor, detect_cast, load_cast
from .expression import Line, plan
from .tts import Engine


def safe_name(s: str, limit: int = 60) -> str:
    s = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "", s).strip().rstrip(".")
    return (s[:limit].strip() or "Untitled")


class Library:
    def __init__(self, root: Path, engine: Engine, log=print):
        self.root = root
        self.books_dir = root / "Books"
        self.inbox = root / "Inbox"
        self.books_dir.mkdir(parents=True, exist_ok=True)
        self.inbox.mkdir(parents=True, exist_ok=True)
        self.engine = engine
        self.log = log
        self._lock = threading.RLock()
        self._wake = threading.Event()
        self._cancel: set[str] = set()
        self.default_voice = engine.default_voice()
        self.default_speed = 1.0

    # ---------------------------------------------------------- records
    def _meta_path(self, folder: Path) -> Path:
        return folder / "book.json"

    def _folders(self) -> list[Path]:
        return [p for p in self.books_dir.iterdir() if self._meta_path(p).exists()]

    def _read(self, folder: Path) -> dict:
        return json.loads(self._meta_path(folder).read_text(encoding="utf-8"))

    def _write(self, folder: Path, meta: dict) -> None:
        tmp = self._meta_path(folder).with_suffix(".tmp")
        tmp.write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
        tmp.replace(self._meta_path(folder))

    def folder_for(self, book_id: str) -> Path | None:
        for f in self._folders():
            if self._read(f).get("id") == book_id:
                return f
        return None

    def list(self) -> list[dict]:
        with self._lock:
            books = [self._public(self._read(f)) for f in self._folders()]
        return sorted(books, key=lambda b: b["added"], reverse=True)

    def get(self, book_id: str) -> dict | None:
        with self._lock:
            f = self.folder_for(book_id)
            return self._public(self._read(f)) if f else None

    @staticmethod
    def _public(m: dict) -> dict:
        out = {k: v for k, v in m.items() if not k.startswith("_")}
        out["chapters"] = [{k: v for k, v in c.items() if not k.startswith("_")} for c in m.get("chapters", [])]
        return out

    # ---------------------------------------------------------- add
    def add(self, filename: str, data_path: Path, voice: str | None = None, speed: float | None = None,
            character_voices: bool = True, cast_file: Path | None = None) -> dict:
        book_id = uuid.uuid4().hex[:10]
        title = safe_name(Path(filename).stem.replace("_", " "))
        with self._lock:
            folder = self.books_dir / f"{title} [{book_id}]"
            folder.mkdir(parents=True)
            src = folder / ("source" + Path(filename).suffix.lower())
            shutil.move(str(data_path), src)
            meta = {
                "id": book_id,
                "title": title,
                "author": None,
                "file": filename,
                "_source": src.name,
                "status": "queued",
                "error": None,
                "voice": voice or self.default_voice,
                "speed": speed or self.default_speed,
                "character_voices": character_voices,
                "engine": self.engine.name,
                "added": time.time(),
                "chapters": [],
                "progress": 0.0,
                "seconds": 0.0,
            }
            if cast_file is not None:
                shutil.copy(cast_file, folder / "cast.json")
            self._write(folder, meta)
        self.log(f"Queued: {filename}")
        self._wake.set()
        return self._public(meta)

    def delete(self, book_id: str) -> bool:
        with self._lock:
            f = self.folder_for(book_id)
            if not f:
                return False
            self._cancel.add(book_id)
            shutil.rmtree(f, ignore_errors=True)
            return True

    def retry(self, book_id: str) -> bool:
        with self._lock:
            f = self.folder_for(book_id)
            if not f:
                return False
            m = self._read(f)
            m["status"], m["error"] = "queued", None
            self._write(f, m)
        self._wake.set()
        return True

    # ---------------------------------------------------------- worker
    def start(self) -> None:
        threading.Thread(target=self._run, daemon=True, name="narrato-worker").start()
        threading.Thread(target=self._watch_inbox, daemon=True, name="narrato-inbox").start()

    def _next_job(self) -> Path | None:
        with self._lock:
            pending = []
            for f in self._folders():
                m = self._read(f)
                if m["status"] in ("queued", "working"):
                    pending.append((m["added"], f))
            return min(pending)[1] if pending else None

    def _run(self) -> None:
        while True:
            folder = self._next_job()
            if folder is None:
                self._wake.wait(5)
                self._wake.clear()
                continue
            try:
                self._process(folder)
            except _Cancelled:
                pass
            except Exception as e:
                traceback.print_exc()
                with self._lock:
                    if folder.exists():
                        m = self._read(folder)
                        m["status"], m["error"] = "failed", str(e)
                        self._write(folder, m)
                self.log(f"Failed: {folder.name}: {e}")

    def _update(self, folder: Path, book_id: str, **changes) -> dict:
        with self._lock:
            if book_id in self._cancel or not folder.exists():
                raise _Cancelled()
            m = self._read(folder)
            m.update(changes)
            self._write(folder, m)
            return m

    def _process(self, folder: Path) -> None:
        m = self._read(folder)
        book_id = m["id"]
        if not m["chapters"]:
            self._update(folder, book_id, status="working")
            self.log(f"Reading the file: {m['file']}")
            book = load_book(folder / m["_source"], m["file"])
            chapters = [
                {"title": c.title, "words": len(c.text.split()), "file": None, "seconds": 0.0, "_text": c.text}
                for c in book.chapters
            ]
            self._update(folder, book_id, title=book.title, author=book.author, chapters=chapters)
            m = self._read(folder)

        cast = None
        if m.get("character_voices") and self.engine.name == "kokoro":
            cast = load_cast(folder / "cast.json")
            if cast is None:
                cast = detect_cast("\n\n".join(c["_text"] for c in m["chapters"]), m["voice"])
                (folder / "cast.json").write_text(json.dumps(cast.to_json(), indent=2), encoding="utf-8")
            self.log(f"Character voices: {', '.join(f'{k}={v}' for k, v in cast.voices.items())}")
        total_words = sum(c["words"] for c in m["chapters"]) or 1
        n = len(m["chapters"])
        digits = max(2, len(str(n)))
        self._update(folder, book_id, status="working")
        self.log(f"Making audio: {m['title']} ({n} chapters, {total_words} words, voice {m['voice']})")
        started = time.time()

        for i, ch in enumerate(m["chapters"]):
            if ch["file"]:
                continue  # done before a restart
            done_words = sum(c["words"] for c in m["chapters"][:i])
            fname = f"{str(i + 1).zfill(digits)} - {safe_name(ch['title'], 50)}.mp3"
            part = folder / (fname + ".part")
            attributor = None
            if cast is not None:
                pov = ch["title"].split(": ", 1)[1] if ": " in ch["title"] else None
                attributor = Attributor(cast, pov)
            lines = plan(ch["_text"], m.get("expressive", True), attributor) or [Line(ch["title"], 1.0, 0.7)]
            # Speak the chapter title first, then the text.
            first_line = ch["_text"].lstrip().split("\n", 1)[0]
            if not (len(first_line) < 80 and first_line[:12].lower() == ch["title"][:12].lower()):
                lines = [Line(ch["title"], 0.95, 1.0)] + lines
            writer = None
            timings = []  # when each line starts and ends, for read-along highlighting
            words_here = 0
            last_save = 0.0
            for line in lines:
                if book_id in self._cancel:
                    raise _Cancelled()
                text = line.text
                spoken = cast.say(text) if cast is not None else text
                audio = self.engine.speak(spoken, line.voice or m["voice"], float(m["speed"]) * line.speed)
                if writer is None:
                    tag = id3_tag(ch["title"], m["title"], m.get("author"), i + 1, n)
                    writer = Mp3Writer(part, self.engine.sample_rate, tag)
                    writer.silence(0.4)
                start = writer.seconds
                writer.write(audio)
                timings.append({"t": text, "a": round(start, 2), "b": round(writer.seconds, 2), "p": line.pause})
                writer.silence(line.pause)
                words_here += len(text.split())
                now = time.time()
                if now - last_save > 2:
                    last_save = now
                    frac = min(1.0, (done_words + min(words_here, ch["words"])) / total_words)
                    self._update(folder, book_id, progress=round(frac, 4), eta=_eta(started, frac, m["progress"]))
            assert writer is not None
            writer.silence(1.0)
            writer.close()
            part.replace(folder / fname)
            (folder / (fname + ".lines.json")).write_text(
                json.dumps({"name": ch["title"], "file": fname, "duration": round(writer.seconds, 2), "lines": timings},
                           ensure_ascii=False), encoding="utf-8")
            m = self._read(folder)
            m["chapters"][i].update(file=fname, seconds=round(writer.seconds, 1))
            self._update(folder, book_id, chapters=m["chapters"],
                         seconds=round(sum(c["seconds"] for c in m["chapters"]), 1),
                         progress=round((done_words + ch["words"]) / total_words, 4))
            self.log(f"  Chapter {i + 1}/{n} done: {ch['title']}")

        self._write_playlist(folder)
        self._update(folder, book_id, status="done", progress=1.0, eta=None, finished=time.time())
        self.log(f"Finished: {m['title']}  ->  {folder}")

    def _write_playlist(self, folder: Path) -> None:
        m = self._read(folder)
        lines = ["#EXTM3U"]
        for c in m["chapters"]:
            if c["file"]:
                lines.append(f"#EXTINF:{int(c['seconds'])},{c['title']}")
                lines.append(c["file"])
        (folder / "playlist.m3u").write_text("\n".join(lines) + "\n", encoding="utf-8")
        # readalong.json: every chapter's sentences with start/end seconds. Copy it to the phone
        # with the MP3s and the listener app highlights the text as it is read.
        chapters = []
        for c in m["chapters"]:
            f = folder / f"{c['file']}.lines.json" if c["file"] else None
            if not f or not f.exists():
                return
            chapters.append(json.loads(f.read_text(encoding="utf-8")))
        (folder / "readalong.json").write_text(
            json.dumps({"title": m["title"], "chapters": chapters}, ensure_ascii=False), encoding="utf-8")

    # ---------------------------------------------------------- inbox
    def _watch_inbox(self) -> None:
        """Books dropped into the Inbox folder get made into audiobooks too."""
        from .extract import SUPPORTED

        seen: dict[Path, int] = {}
        while True:
            try:
                for p in self.inbox.iterdir():
                    if not p.is_file() or p.suffix.lower() not in SUPPORTED:
                        continue
                    size = p.stat().st_size
                    if seen.get(p) == size:  # size stable for one pass: done copying
                        seen.pop(p, None)
                        tmp = self.root / ".uploads" / (uuid.uuid4().hex + p.suffix)
                        tmp.parent.mkdir(exist_ok=True)
                        shutil.move(str(p), tmp)
                        self.add(p.name, tmp)
                    else:
                        seen[p] = size
            except Exception as e:
                self.log(f"Inbox problem: {e}")
            time.sleep(3)


class _Cancelled(Exception):
    pass


def _eta(started: float, frac: float, start_frac: float) -> float | None:
    gained = frac - start_frac
    if gained <= 0.002:
        return None
    elapsed = time.time() - started
    return round(elapsed / gained * (1 - frac))
