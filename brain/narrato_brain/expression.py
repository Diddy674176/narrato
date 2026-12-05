"""Make narration less flat.

Kokoro takes its intonation from the words and punctuation, so we keep the
punctuation intact, read one sentence at a time, and then shape delivery the
way a human narrator would: dialogue a touch livelier, exclamations quicker,
whispers and sad moments slower, and real pauses for dramatic ellipses,
paragraph turns and scene breaks.
"""
from __future__ import annotations

import re
from dataclasses import dataclass

from .tts import sentence_pieces


@dataclass
class Line:
    text: str
    speed: float  # multiplier on the book's speed
    pause: float  # seconds of silence after


_SCENE_BREAK = re.compile(r"^\s*([*#~•·=_-]\s*){1,7}$|^\s*(◇|◆|❖|§)+\s*$")
_QUOTE_OPEN = "\"“‘'«"

_SLOW = re.compile(
    r"\b(whisper\w*|murmur\w*|softly|quietly|gently|sigh\w*|tears?|wept|weep\w*|sob\w*|"
    r"grief|mourn\w*|trembl\w*|slowly|silence|alone|dying|died|dead|goodbye|lonely|ached)\b",
    re.I,
)
_FAST = re.compile(
    r"\b(shout\w*|scream\w*|yell\w*|ran|run(ning)?|raced?|rushed?|sprint\w*|suddenly|"
    r"exploded?|crash\w*|slammed|grabbed|lunged|faster|hurry|now!)\b",
    re.I,
)


def _speed_for(text: str) -> float:
    s = 1.0
    t = text.strip()
    if t[:1] in _QUOTE_OPEN:
        s *= 1.04  # dialogue: a little more alive than the narration around it
    end = t.rstrip("\"'”’»)]")
    if end.endswith("!"):
        s *= 1.07
    elif end.endswith(("…", "...")):
        s *= 0.95
    if _SLOW.search(t):
        s *= 0.92
    elif _FAST.search(t):
        s *= 1.06
    return max(0.85, min(1.15, s))


def _pause_for(text: str, para_end: bool) -> float:
    end = text.rstrip().rstrip("\"'”’»)]")
    if para_end:
        return 0.75
    if end.endswith(("…", "...", "—", "--")):
        return 0.6  # trailing off or cut short: let it hang
    if end.endswith(("?", "!")):
        return 0.4
    return 0.3


def plan(text: str, expressive: bool = True) -> list[Line]:
    """Split a chapter into spoken lines with delivery hints."""
    lines: list[Line] = []
    for para in re.split(r"\n\s*\n", text):
        if not para.strip():
            continue
        if _SCENE_BREAK.match(para):
            if lines:
                lines[-1].pause = max(lines[-1].pause, 1.6)
            continue
        for piece, para_end in sentence_pieces(para):
            if expressive:
                lines.append(Line(piece, _speed_for(piece), _pause_for(piece, para_end)))
            else:
                lines.append(Line(piece, 1.0, 0.7 if para_end else 0.25))
    return lines
