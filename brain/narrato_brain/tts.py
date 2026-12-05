"""Offline voices.

Engines, tried in this order unless one is chosen in settings:
  kokoro  - Kokoro neural voice (the same voices the Narrato phone app uses)
  piper   - any Piper .onnx voice you already have
  windows - the voices built into Windows (no download at all)
All of them run on this PC with no internet.
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
import tempfile
import wave
from dataclasses import dataclass
from pathlib import Path

import numpy as np

SAMPLE_RATE = 24000


@dataclass
class Voice:
    id: str
    label: str
    engine: str
    female: bool | None = None


class Engine:
    name = "base"
    sample_rate = SAMPLE_RATE

    def voices(self) -> list[Voice]:
        raise NotImplementedError

    def default_voice(self) -> str:
        return self.voices()[0].id

    def speak(self, text: str, voice: str, speed: float) -> np.ndarray:
        """Return mono float32 samples in [-1, 1] at self.sample_rate."""
        raise NotImplementedError


# ------------------------------------------------------------------ kokoro

KOKORO_LABELS = {
    "af_heart": "★ Heart (warm female, best rated)",
    "af_bella": "★ Bella (audiobook female)",
    "af_nicole": "Nicole (soft, close female)",
    "af_sarah": "Sarah (calm female)",
    "af_aoede": "Aoede (elegant female)",
    "af_kore": "Kore (quiet female)",
    "af_nova": "Nova (bright female)",
    "af_sky": "Sky (young adult female)",
    "af_alloy": "Alloy (firm female)",
    "af_jessica": "Jessica (older female)",
    "af_river": "River (cool female)",
    "bf_emma": "Emma (British female)",
    "bf_isabella": "Isabella (British female)",
    "bf_alice": "Alice (British female)",
    "bf_lily": "Lily (British female)",
    "am_michael": "Michael (male narrator)",
    "am_fenrir": "Fenrir (deep male)",
    "am_puck": "Puck (lively male)",
    "am_onyx": "Onyx (low male)",
    "am_adam": "Adam (male)",
    "am_echo": "Echo (male)",
    "am_eric": "Eric (male)",
    "am_liam": "Liam (male)",
    "bm_george": "George (British male)",
    "bm_fable": "Fable (British male)",
    "bm_lewis": "Lewis (British male)",
    "bm_daniel": "Daniel (British male)",
}

KOKORO_LANG = {"a": "en-us", "b": "en-gb", "e": "es", "f": "fr-fr", "h": "hi", "i": "it", "p": "pt-br",
               "j": "ja", "z": "cmn"}


class KokoroEngine(Engine):
    name = "kokoro"

    def __init__(self, model: Path, voices_file: Path):
        from kokoro_onnx import Kokoro

        self._k = Kokoro(str(model), str(voices_file))
        self._ids = sorted(self._k.get_voices())

    def voices(self) -> list[Voice]:
        out = []
        english = [v for v in self._ids if v[:1] in "ab"]
        english.sort(key=lambda v: (v not in KOKORO_LABELS, list(KOKORO_LABELS).index(v) if v in KOKORO_LABELS else 0, v))
        for v in english:
            out.append(Voice(v, KOKORO_LABELS.get(v, v), self.name, v[1:2] == "f"))
        return out

    def default_voice(self) -> str:
        return "af_heart" if "af_heart" in self._ids else self._ids[0]

    def speak(self, text: str, voice: str, speed: float) -> np.ndarray:
        lang = KOKORO_LANG.get(voice[:1], "en-us")
        speed = max(0.5, min(2.0, speed))
        samples, sr = self._k.create(text, voice=voice, speed=speed, lang=lang)
        self.sample_rate = sr
        return np.asarray(samples, dtype=np.float32)


# ------------------------------------------------------------------- piper

class PiperEngine(Engine):
    """Uses Piper voices (*.onnx with a matching *.onnx.json) found in a folder."""

    name = "piper"

    def __init__(self, folder: Path):
        from piper import PiperVoice  # type: ignore

        self._PiperVoice = PiperVoice
        self._models = {p.stem: p for p in sorted(folder.rglob("*.onnx")) if Path(str(p) + ".json").exists()}
        if not self._models:
            raise RuntimeError(f"No Piper voices in {folder}")
        self._loaded: dict[str, object] = {}

    def voices(self) -> list[Voice]:
        return [Voice(k, k, self.name) for k in self._models]

    def speak(self, text: str, voice: str, speed: float) -> np.ndarray:
        if voice not in self._loaded:
            self._loaded[voice] = self._PiperVoice.load(str(self._models[voice]))
        pv = self._loaded[voice]
        self.sample_rate = pv.config.sample_rate  # type: ignore[attr-defined]
        chunks = []
        try:  # piper-tts >= 1.3
            from piper import SynthesisConfig  # type: ignore

            cfg = SynthesisConfig(length_scale=1.0 / max(speed, 0.1))
            for ch in pv.synthesize(text, syn_config=cfg):  # type: ignore[attr-defined]
                chunks.append(ch.audio_float_array)
        except ImportError:  # older piper-tts
            for raw in pv.synthesize_stream_raw(text, length_scale=1.0 / max(speed, 0.1)):  # type: ignore
                chunks.append(np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768)
        return np.concatenate(chunks) if chunks else np.zeros(0, np.float32)


# ----------------------------------------------------------------- windows

_PS_LIST = r"""
Add-Type -AssemblyName System.Speech
$s = New-Object System.Speech.Synthesis.SpeechSynthesizer
foreach ($v in $s.GetInstalledVoices()) { if ($v.Enabled) { $i=$v.VoiceInfo; "$($i.Name)|$($i.Gender)" } }
"""

_PS_SPEAK = r"""
param([string]$Voice, [int]$Rate, [string]$InFile, [string]$OutFile)
Add-Type -AssemblyName System.Speech
$s = New-Object System.Speech.Synthesis.SpeechSynthesizer
if ($Voice) { $s.SelectVoice($Voice) }
$s.Rate = $Rate
$fmt = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(24000, [System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen, [System.Speech.AudioFormat.AudioChannel]::Mono)
$s.SetOutputToWaveFile($OutFile, $fmt)
$s.Speak([IO.File]::ReadAllText($InFile, [Text.Encoding]::UTF8))
$s.Dispose()
"""


class WindowsEngine(Engine):
    name = "windows"

    def __init__(self):
        if sys.platform != "win32":
            raise RuntimeError("Windows voices only exist on Windows")
        self._ps = shutil.which("powershell") or "powershell"
        out = subprocess.run([self._ps, "-NoProfile", "-Command", _PS_LIST], capture_output=True, text=True,
                             timeout=60, creationflags=0x08000000)
        self._voices = []
        for line in out.stdout.splitlines():
            if "|" in line:
                name, gender = line.strip().rsplit("|", 1)
                self._voices.append(Voice(name, name, self.name, gender.lower() == "female"))
        if not self._voices:
            raise RuntimeError("No Windows voices found")
        self._script = Path(tempfile.gettempdir()) / "narrato_brain_speak.ps1"
        self._script.write_text(_PS_SPEAK, encoding="utf-8")

    def voices(self) -> list[Voice]:
        return self._voices

    def default_voice(self) -> str:
        for v in self._voices:
            if v.female:
                return v.id
        return self._voices[0].id

    def speak(self, text: str, voice: str, speed: float) -> np.ndarray:
        rate = int(max(-10, min(10, round((speed - 1.0) * 10))))
        with tempfile.TemporaryDirectory() as td:
            src, dst = Path(td, "in.txt"), Path(td, "out.wav")
            src.write_text(text, encoding="utf-8")
            subprocess.run([self._ps, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(self._script),
                            "-Voice", voice, "-Rate", str(rate), "-InFile", str(src), "-OutFile", str(dst)],
                           check=True, capture_output=True, timeout=600, creationflags=0x08000000)
            with wave.open(str(dst)) as w:
                self.sample_rate = w.getframerate()
                data = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16)
        return data.astype(np.float32) / 32768


# ------------------------------------------------------------------ choose

def load_engine(models_dir: Path, preferred: str | None = None) -> Engine:
    """Load the preferred engine, falling back through the others."""
    order = ["kokoro", "piper", "windows"]
    if preferred in order:
        order.remove(preferred)
        order.insert(0, preferred)
    errors = []
    for name in order:
        try:
            if name == "kokoro":
                model = _first(models_dir, ["kokoro-v1.0.onnx", "kokoro-v1.0.fp16.onnx", "kokoro-v1.0.int8.onnx"])
                voices = _first(models_dir, ["voices-v1.0.bin"])
                if not model or not voices:
                    raise RuntimeError("Kokoro model files not downloaded")
                return KokoroEngine(model, voices)
            if name == "piper":
                folder = Path(os.environ.get("NARRATO_PIPER_DIR", models_dir / "piper"))
                if not folder.exists():
                    raise RuntimeError("no piper folder")
                return PiperEngine(folder)
            if name == "windows":
                return WindowsEngine()
        except Exception as e:  # keep trying the next engine
            errors.append(f"{name}: {e}")
    raise RuntimeError("No voice engine could start. " + "; ".join(errors))


def _first(folder: Path, names: list[str]) -> Path | None:
    for n in names:
        p = folder / n
        if p.exists():
            return p
    return None


# ------------------------------------------------------------ text pieces

_SENT_END = re.compile(r"([.!?…][\"'”’)\]]*)\s+(?=[\"'“‘(\[]?[A-Z0-9])")
_ABBREV = re.compile(r"\b(Mr|Mrs|Ms|Dr|St|Jr|Sr|Prof|Mt|vs|etc|e\.g|i\.e)\.$", re.I)


def sentence_pieces(text: str, max_chars: int = 350) -> list[tuple[str, bool]]:
    """Split text into speakable pieces. Returns (piece, ends_paragraph)."""
    out: list[tuple[str, bool]] = []
    for para in re.split(r"\n\s*\n", text):
        para = " ".join(para.split())
        if not para:
            continue
        sentences = [x.strip() for x in _SENT_END.sub("\\1\n", para).split("\n") if x.strip()]
        merged: list[str] = []
        for s in sentences:
            if merged and _ABBREV.search(merged[-1]):
                merged[-1] += " " + s
            else:
                merged.append(s)
        buf = ""
        pieces: list[str] = []
        for s in merged:
            while len(s) > max_chars:  # one huge sentence: cut at a comma or space
                cut = max(s.rfind(", ", 0, max_chars), s.rfind("; ", 0, max_chars))
                if cut < max_chars // 3:
                    cut = s.rfind(" ", 0, max_chars)
                if cut <= 0:
                    cut = max_chars
                if buf:
                    pieces.append(buf)
                    buf = ""
                pieces.append(s[: cut + 1].strip())
                s = s[cut + 1 :].strip()
            if buf and len(buf) + 1 + len(s) > max_chars:
                pieces.append(buf)
                buf = s
            else:
                buf = f"{buf} {s}".strip()
        if buf:
            pieces.append(buf)
        for i, p in enumerate(pieces):
            if re.search(r"\w", p):
                out.append((p, i == len(pieces) - 1))
    return out
