import json, sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
from narrato_brain.extract import load_book
from narrato_brain.characters import load_cast, Attributor
from narrato_brain.expression import plan, Line
book = load_book(Path(sys.argv[2]), Path(sys.argv[2]).name)
cast = load_cast(Path(sys.argv[3]))
out = []
for ch in book.chapters:
    pov = ch.title.split(": ", 1)[1] if ": " in ch.title else None
    lines = plan(ch.text, True, Attributor(cast, pov)) or [Line(ch.title, 1.0, 0.7)]
    first = ch.text.lstrip().split("\n", 1)[0]
    if not (len(first) < 80 and first[:12].lower() == ch.title[:12].lower()):
        lines = [Line(ch.title, 0.95, 1.0)] + lines
    out.append({"title": ch.title, "lines": [{"t": l.text, "p": l.pause, "s": l.speed, "v": l.voice} for l in lines]})
json.dump({"title": book.title, "chapters": out}, open(sys.argv[4], "w"), ensure_ascii=False)
print(book.title, len(out))
for c in out[:3]+out[-2:]: print(c["title"], len(c["lines"]))
