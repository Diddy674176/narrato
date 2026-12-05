"""Start Narrato Brain:  python -m narrato_brain"""
from __future__ import annotations

import argparse
import json
import os
import secrets
import socket
import sys
import time
import urllib.request
from pathlib import Path

from . import __version__

MODEL_URL = "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/"
MODEL_FILES = {"full": "kokoro-v1.0.onnx", "small": "kokoro-v1.0.int8.onnx"}
VOICES_FILE = "voices-v1.0.bin"


def default_root() -> Path:
    env = os.environ.get("NARRATO_HOME")
    if env:
        return Path(env)
    if sys.platform == "win32" and Path("D:/").exists():
        return Path("D:/Narrato")
    return Path.home() / "Narrato"


def lan_ips() -> list[str]:
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ips.append(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in ips and not ip.startswith("127."):
                ips.append(ip)
    except OSError:
        pass
    # Tailscale addresses (100.x) last so the home Wi-Fi address shows first.
    return sorted(ips, key=lambda ip: ip.startswith("100."))


def download(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".download")
    print(f"Downloading {dest.name} (one time only)...")
    with urllib.request.urlopen(url) as r, open(tmp, "wb") as f:
        total = int(r.headers.get("Content-Length") or 0)
        got = 0
        last = 0.0
        while True:
            chunk = r.read(1024 * 1024)
            if not chunk:
                break
            f.write(chunk)
            got += len(chunk)
            if total and time.time() - last > 0.5:
                last = time.time()
                print(f"\r  {got * 100 // total:3d}%  ({got >> 20} of {total >> 20} MB)", end="", flush=True)
    print("\r  100%" + " " * 30)
    tmp.replace(dest)


def ensure_kokoro(models: Path, size: str) -> None:
    for name in (MODEL_FILES[size], VOICES_FILE):
        if not (models / name).exists():
            try:
                download(MODEL_URL + name, models / name)
            except Exception as e:
                print(f"  Couldn't download {name}: {e}")
                print("  I'll use another voice on this PC instead.")
                return


def load_settings(root: Path) -> dict:
    p = root / "settings.json"
    s = {}
    if p.exists():
        try:
            s = json.loads(p.read_text(encoding="utf-8"))
        except Exception:
            s = {}
    changed = False
    if "access_code" not in s:
        alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        s["access_code"] = "".join(secrets.choice(alphabet) for _ in range(6))
        changed = True
    for k, v in {"port": 8765, "engine": "kokoro", "voice": None, "speed": 1.0, "model_size": "full"}.items():
        if k not in s:
            s[k] = v
            changed = True
    if changed:
        root.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps(s, indent=2), encoding="utf-8")
    return s


def print_qr(url: str) -> None:
    try:
        import segno

        segno.make(url, error="m").terminal(compact=True)
    except Exception:
        pass


def main() -> None:
    ap = argparse.ArgumentParser(prog="narrato-brain", description="Turn books into MP3 audiobooks on this PC.")
    ap.add_argument("--home", type=Path, help="Where books and audio are kept (default D:\\Narrato or ~/Narrato)")
    ap.add_argument("--port", type=int)
    ap.add_argument("--engine", choices=["kokoro", "piper", "windows"])
    ap.add_argument("--no-code", action="store_true", help="Don't ask phones for an access code")
    ap.add_argument("--convert", type=Path, metavar="BOOK", help="Just convert one book file and exit")
    ap.add_argument("--cast", type=Path, help="With --convert: a cast.json choosing each character's voice")
    ap.add_argument("--voice", help="With --convert: narrator voice id, e.g. af_heart")
    ap.add_argument("--one-voice", action="store_true", help="With --convert: no character voices")
    args = ap.parse_args()

    root = args.home or default_root()
    root.mkdir(parents=True, exist_ok=True)
    settings = load_settings(root)
    models = root / "models"
    engine_name = args.engine or settings["engine"]

    print(f"\n  Narrato Brain {__version__}\n")
    if engine_name == "kokoro":
        ensure_kokoro(models, settings.get("model_size", "full"))

    from .jobs import Library
    from .tts import load_engine

    print("Loading the voice...")
    engine = load_engine(models, engine_name)
    lib = Library(root, engine)
    if settings.get("voice") and any(v.id == settings["voice"] for v in engine.voices()):
        lib.default_voice = settings["voice"]
    lib.default_speed = float(settings.get("speed") or 1.0)
    print(f"Voice engine: {engine.name}   default voice: {lib.default_voice}")

    if args.convert:
        import shutil
        import tempfile

        tmp = Path(tempfile.mkdtemp()) / args.convert.name
        shutil.copy(args.convert, tmp)
        book = lib.add(args.convert.name, tmp, voice=args.voice, character_voices=not args.one_voice,
                       cast_file=args.cast)
        folder = lib.folder_for(book["id"])
        lib._process(folder)  # noqa: SLF001 - run in the foreground
        print(f"\nDone. Your audiobook is in:\n  {folder}\n")
        return

    from .server import serve

    port = args.port or int(settings["port"])
    code = "" if args.no_code else settings["access_code"]
    httpd = serve(lib, "0.0.0.0", port, code)
    lib.start()

    ips = lan_ips()
    first = f"http://{ips[0]}:{port}" if ips else f"http://localhost:{port}"
    print("\n" + "=" * 60)
    print("  Narrato Brain is running. Keep this window open.\n")
    print("  On your phone (same Wi-Fi), open:")
    for ip in ips or ["localhost"]:
        tag = "   (Tailscale - works away from home)" if ip.startswith("100.") else ""
        print(f"     http://{ip}:{port}{tag}")
    if code:
        print(f"\n  Access code:  {code}")
    print(f"\n  Audiobooks are saved in:  {root / 'Books'}")
    print(f"  You can also drop books into:  {root / 'Inbox'}")
    print("=" * 60)
    print("\n  Or scan this with your phone camera:\n")
    print_qr(first + (f"/?code={code}" if code else ""))
    sys.stdout.flush()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\nStopped.")


if __name__ == "__main__":
    main()
