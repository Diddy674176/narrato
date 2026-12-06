import json

import numpy as np

from narrato_brain.jobs import Library


class FakeEngine:
    name = "fake"
    sample_rate = 24000

    def speak(self, text, voice, speed):
        return np.full(int(24000 * 0.05 * len(text.split())), 0.1, dtype=np.float32)

    def voices(self):
        return []

    def default_voice(self):
        return "af_heart"


def test_readalong_file_has_every_line_in_order(tmp_path):
    lib = Library(tmp_path, FakeEngine(), log=lambda *a: None)
    src = tmp_path / "b.txt"
    src.write_text("Chapter One\n\nHello there. This is a test.\n\nAnother paragraph!\n\nChapter Two\n\nThe end.",
                   encoding="utf-8")
    book = lib.add("b.txt", src, voice="af_heart", character_voices=False)
    folder = lib.folder_for(book["id"])
    lib._process(folder)
    ra = json.loads((folder / "readalong.json").read_text(encoding="utf-8"))
    assert [c["file"] for c in ra["chapters"]] == ["01 - Chapter One.mp3", "02 - Chapter Two.mp3"]
    lines = ra["chapters"][0]["lines"]
    assert [ln["t"] for ln in lines][1:] == ["Hello there. This is a test.", "Another paragraph!"]
    for a, b in zip(lines, lines[1:]):
        assert a["a"] < a["b"] <= b["a"]
