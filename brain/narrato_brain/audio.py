"""MP3 encoding with simple ID3 tags, no ffmpeg needed."""
from __future__ import annotations

import struct
from pathlib import Path

import numpy as np


def _frame(fid: str, text: str) -> bytes:
    data = b"\x01" + text.encode("utf-16")  # UTF-16 with BOM
    return fid.encode("ascii") + struct.pack(">I", len(data)) + b"\x00\x00" + data


def id3_tag(title: str, album: str, artist: str | None, track: int, total: int) -> bytes:
    frames = _frame("TIT2", title) + _frame("TALB", album) + _frame("TRCK", f"{track}/{total}")
    frames += _frame("TCON", "Audiobook")
    if artist:
        frames += _frame("TPE1", artist)
    size = len(frames)
    syncsafe = bytes([(size >> 21) & 0x7F, (size >> 14) & 0x7F, (size >> 7) & 0x7F, size & 0x7F])
    return b"ID3\x03\x00\x00" + syncsafe + frames


class Mp3Writer:
    """Stream float samples into an MP3 file chunk by chunk."""

    def __init__(self, path: Path, sample_rate: int, tag: bytes, kbps: int = 64):
        import lameenc

        self._enc = lameenc.Encoder()
        self._enc.set_bit_rate(kbps)
        self._enc.set_in_sample_rate(sample_rate)
        self._enc.set_channels(1)
        self._enc.set_quality(2)
        self._f = open(path, "wb")
        self._f.write(tag)
        self.seconds = 0.0
        self._sr = sample_rate

    def write(self, samples: np.ndarray) -> None:
        if samples.size == 0:
            return
        pcm = (np.clip(samples, -1.0, 1.0) * 32767).astype("<i2").tobytes()
        self._f.write(self._enc.encode(pcm))
        self.seconds += samples.size / self._sr

    def silence(self, seconds: float) -> None:
        self.write(np.zeros(int(self._sr * seconds), dtype=np.float32))

    def close(self) -> None:
        self._f.write(self._enc.flush())
        self._f.close()
