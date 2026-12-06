"""Give each character their own voice.

The narrator voice reads everything outside quotation marks. Speech inside
quotes is read by the character who says it, found from speech tags
("..." Elara said), from who the narration around the quote is about, or,
for back-and-forth dialogue with no tags, by alternating between the last
two speakers. When we can't tell, the narrator reads it, which is always
better than the wrong voice.
"""
from __future__ import annotations

import json
import re
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path

FEMALE_VOICES = ["af_bella", "af_nicole", "bf_emma", "af_sarah", "af_kore", "bf_isabella", "af_aoede",
                 "af_river", "af_nova", "bf_alice", "af_jessica", "af_alloy", "bf_lily", "af_sky"]
MALE_VOICES = ["am_michael", "am_fenrir", "bm_george", "am_onyx", "am_puck", "bm_fable", "bm_daniel",
               "bm_lewis", "am_eric", "am_liam", "am_echo", "am_adam"]
NEUTRAL_VOICES = ["af_sky", "am_puck"]

SPEECH_VERBS = (r"said|says|asked|asks|replied|whispered|shouted|called|answered|muttered|snapped|told|added|"
                r"murmured|breathed|cried|demanded|admitted|repeated|continued|insisted|agreed|began|"
                r"hissed|growled|laughed|sighed|offered|warned|yelled|screamed|pointed out|went on")
_NOT_NAMES = {"He", "She", "They", "It", "I", "You", "We", "The", "A", "An", "Nobody", "Everyone", "This",
              "That", "Then", "But", "And", "So", "There", "Here", "What", "When", "Yes", "No", "Not",
              "His", "Her", "Their", "My", "Our", "Your", "Someone", "Somebody", "One", "Two", "Master",
              "Lord", "Lady", "Sir", "Captain", "Chapter", "Part", "Book"}

QUOTE_CHARS = "\"“”"


@dataclass
class Cast:
    narrator: str
    voices: dict[str, str] = field(default_factory=dict)  # name -> voice id
    genders: dict[str, str] = field(default_factory=dict)  # name -> f / m / n
    aliases: dict[str, str] = field(default_factory=dict)  # "Elara Vale" -> "Elara"
    pronounce: dict[str, str] = field(default_factory=dict)  # "Elara" -> "Elarra" (how to say it)

    def say(self, text: str) -> str:
        """Respell names the voice would otherwise mispronounce."""
        for word, spoken in self.pronounce.items():
            text = re.sub(rf"\b{re.escape(word)}\b", spoken, text)
        return text

    def to_json(self) -> dict:
        return {"narrator": self.narrator, "voices": self.voices, "genders": self.genders, "aliases": self.aliases,
                "pronounce": self.pronounce}

    @classmethod
    def from_json(cls, d: dict) -> "Cast":
        return cls(d["narrator"], d.get("voices", {}), d.get("genders", {}), d.get("aliases", {}),
                   d.get("pronounce", {}))

    def resolve(self, name: str | None) -> str | None:
        if not name:
            return None
        name = self.aliases.get(name, name)
        if name in self.voices:
            return name
        first = name.split()[0]
        return first if first in self.voices else None


def detect_cast(text: str, narrator: str, max_characters: int = 24) -> Cast:
    """Find the people who speak, guess their gender from nearby pronouns."""
    flat = " ".join(text.split())
    counts: Counter[str] = Counter()
    name = r"([A-Z][a-z]+(?:\s[A-Z][a-z]+)?)"
    for m in re.finditer(rf"(?:{SPEECH_VERBS})\s+{name}", flat):
        counts[m.group(1)] += 1
    for m in re.finditer(rf"{name}\s+(?:{SPEECH_VERBS})\b", flat):
        counts[m.group(1)] += 1
    firsts: Counter[str] = Counter()
    aliases: dict[str, str] = {}
    for full, n in counts.items():
        first = full.split()[0]
        if first in _NOT_NAMES:
            continue
        firsts[first] += n
        if " " in full:
            aliases[full] = first
    cast = Cast(narrator)
    f_pool = [v for v in FEMALE_VOICES if v != narrator]
    m_pool = [v for v in MALE_VOICES if v != narrator]
    n_pool = [v for v in NEUTRAL_VOICES if v != narrator]
    for first, n in firsts.most_common(max_characters):
        if n < 2:
            break
        g = _gender(flat, first)
        cast.genders[first] = g
        pool = f_pool if g == "f" else m_pool if g == "m" else n_pool
        if not pool:
            pool = f_pool if g == "f" else m_pool
        voice = pool.pop(0) if len(pool) > 1 else pool[0]
        cast.voices[first] = voice
    cast.aliases = {k: v for k, v in aliases.items() if v in cast.voices}
    return cast


def _gender(flat: str, name: str) -> str:
    f = m = t = 0
    for mt in re.finditer(rf"\b{name}\b[^.!?\"]{{0,80}}", flat):
        s = f" {mt.group(0)} "
        f += len(re.findall(r"\b(she|her|herself)\b", s))
        m += len(re.findall(r"\b(he|his|him|himself)\b", s))
        t += len(re.findall(r"\b(they|their|themself)\b", s))
    if t > max(f, m):
        return "n"
    return "f" if f > m else "m"


# ------------------------------------------------------------------ attribution

@dataclass
class Segment:
    text: str
    speaker: str | None  # None = narrator


def split_quotes(para: str) -> list[tuple[str, bool]]:
    """Split a paragraph into (text, is_quote) runs, quote marks kept."""
    out: list[tuple[str, bool]] = []
    buf = ""
    inside = False
    for ch in para:
        if ch in QUOTE_CHARS:
            opening = (ch == "“") or (ch == '"' and not inside)
            if opening and not inside:
                if buf.strip():
                    out.append((buf, False))
                buf, inside = ch, True
                continue
            if inside and ch != "“":
                buf += ch
                out.append((buf, True))
                buf, inside = "", False
                continue
        buf += ch
    if buf.strip():
        out.append((buf, inside))
    return out


class Attributor:
    """Works through a chapter paragraph by paragraph, remembering context."""

    def __init__(self, cast: Cast, pov: str | None = None):
        self.cast = cast
        self.pov = cast.resolve(pov) if pov else None
        self.recent: list[str] = []  # speakers of recent dialogue paragraphs
        self.last_was_dialogue = False
        self._names = sorted(set(cast.voices) | set(cast.aliases), key=len, reverse=True)
        self._name_re = re.compile(r"\b(" + "|".join(re.escape(n) for n in self._names) + r")\b") if self._names else None

    def _gender_match(self, pronoun: str) -> str | None:
        g = "f" if pronoun.lower() in ("she", "her") else "m" if pronoun.lower() in ("he", "him") else "n"
        if self.pov and self.cast.genders.get(self.pov) == g:
            return self.pov
        for s in reversed(self.recent[-4:]):
            if self.cast.genders.get(s) == g:
                return s
        return None

    def paragraph(self, para: str) -> list[Segment]:
        runs = split_quotes(para)
        if not any(q for _, q in runs) or self._name_re is None:
            self.last_was_dialogue = False
            if self._name_re is not None:  # a narration paragraph about someone resets alternation
                self.recent = self.recent[-2:]
            return [Segment(para, None)]
        narration = " ".join(t for t, q in runs if not q)
        speaker = self._tagged(narration)
        generic = re.search(rf"(?:{SPEECH_VERBS})\s+(?:the|a|an|one)\s+[a-z]+|\b(?:the|a|an|one of them)\s+(?:[a-z]+\s+){{0,2}}(?:{SPEECH_VERBS})\b",
                            narration)
        if speaker is None and generic:
            pass  # someone without a voice of their own ("said the guard"): narrator reads it
        elif speaker is None and narration.strip():
            before = runs[0][0] if not runs[0][1] else ""
            m = self._name_re.search(before.strip().split(". ")[-1]) if before.strip() else None
            if m and m.start() < 3:
                speaker = self.cast.resolve(m.group(1))  # "Malach set down the pot. "Yes,""
            else:
                pm = re.search(rf"\b(she|he|they)\s+(?:{SPEECH_VERBS})\b|(?:{SPEECH_VERBS})\s+(she|he|they)\b",
                               narration, re.I)
                if pm:
                    speaker = self._gender_match(pm.group(1) or pm.group(2))
        if speaker is None and not generic and not narration.strip() and self.last_was_dialogue and self.recent:
            # Back-and-forth with no tags: the other person in the conversation.
            last = self.recent[-1]
            others = [r for r in reversed(self.recent[-4:-1]) if r and r != last]
            if last and others:
                speaker = others[0]
            elif last and self.pov and last != self.pov:
                speaker = self.pov
            elif last and last == self.pov:
                speaker = next((r for r in reversed(self.recent[:-1]) if r and r != last), None)
        # A paragraph can hold two speakers ("...," he said. "...," said Brin.):
        # a tag right next to a quote wins over the paragraph's main speaker.
        per_quote: list[str | None] = []
        for i, (t, q) in enumerate(runs):
            if not q:
                continue
            near = None
            wrong = False
            for j in (i + 1, i - 1):
                if 0 <= j < len(runs) and not runs[j][1]:
                    near = self._tagged(runs[j][0], strict=True)
                    if near:
                        break
                    pm = re.match(rf"\W*(she|he|they)\s+(?:\w+\s+)?(?:{SPEECH_VERBS})\b", runs[j][0].strip(), re.I)
                    if pm:
                        g = {"she": "f", "he": "m", "they": "n"}[pm.group(1).lower()]
                        if speaker and self.cast.genders.get(speaker) != g:
                            near = self._gender_match(pm.group(1))
                            wrong = near is None or near == speaker
                        break
            per_quote.append(None if wrong else (near or speaker))
        main = next((s for s in per_quote if s), None)
        self.recent.append(main or "")
        self.last_was_dialogue = True
        out, k = [], 0
        for t, q in runs:
            if q:
                out.append(Segment(t, per_quote[k]))
                k += 1
            else:
                out.append(Segment(t, None))
        return out

    def _tagged(self, narration: str, strict: bool = False) -> str | None:
        names = "|".join(re.escape(n) for n in self._names)
        if strict:  # only a tag at the very start of the run: '," said Brin.' / '," Brin said,'
            narration = narration.strip()[:40]
            m = re.match(rf"\W*(?:{SPEECH_VERBS})\s+({names})\b", narration) or \
                re.match(rf"\W*({names})\s+(?:\w+\s+)?(?:{SPEECH_VERBS})\b", narration)
            return self.cast.resolve(m.group(1)) if m else None
        m = re.search(rf"(?:{SPEECH_VERBS})\s+({names})\b", narration) or \
            re.search(rf"\b({names})\s+(?:\w+\s+)?(?:{SPEECH_VERBS})\b", narration)
        return self.cast.resolve(m.group(1)) if m else None


def load_cast(path: Path) -> Cast | None:
    try:
        return Cast.from_json(json.loads(path.read_text(encoding="utf-8")))
    except (OSError, ValueError, KeyError):
        return None
