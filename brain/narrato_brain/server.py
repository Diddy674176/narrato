"""Tiny web server your phone talks to. Standard library only."""
from __future__ import annotations

import io
import json
import mimetypes
import os
import re
import secrets
import shutil
import tempfile
import uuid
import zipfile
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlparse

from . import __version__
from .jobs import Library

WEB = Path(__file__).parent / "web"
MAX_UPLOAD = 1024 * 1024 * 1024  # 1 GB


def make_handler(lib: Library, access_code: str):
    class Handler(BaseHTTPRequestHandler):
        server_version = f"NarratoBrain/{__version__}"
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):  # keep the console readable
            pass

        # ------------------------------------------------ helpers
        def _cors(self):
            origin = self.headers.get("Origin")
            self.send_header("Access-Control-Allow-Origin", origin or "*")
            self.send_header("Vary", "Origin")
            self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Access-Code, Range")
            self.send_header("Access-Control-Allow-Methods", "GET, PUT, POST, DELETE, OPTIONS")
            self.send_header("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
            # Lets an https page (Narrato on GitHub Pages) reach this PC on the local network in Chrome.
            self.send_header("Access-Control-Allow-Private-Network", "true")

        def _json(self, obj, status=200):
            body = json.dumps(obj).encode()
            self.send_response(status)
            self._cors()
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _error(self, status, message):
            self._json({"error": message}, status)

        def _authed(self, query) -> bool:
            if not access_code:
                return True
            code = self.headers.get("X-Access-Code") or (query.get("code") or [""])[0]
            if secrets.compare_digest(code.strip().upper(), access_code):
                return True
            self._error(401, "Wrong access code. It's shown in the Narrato Brain window on your PC.")
            return False

        def _send_file(self, path: Path, download_name: str | None = None):
            size = path.stat().st_size
            ctype = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
            start, end = 0, size - 1
            rng = self.headers.get("Range")
            status = 200
            if rng:
                m = re.match(r"bytes=(\d*)-(\d*)", rng)
                if m:
                    if m.group(1):
                        start = int(m.group(1))
                        if m.group(2):
                            end = min(int(m.group(2)), size - 1)
                    elif m.group(2):
                        start = max(0, size - int(m.group(2)))
                    if start > end:
                        self.send_response(416)
                        self._cors()
                        self.send_header("Content-Range", f"bytes */{size}")
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                    status = 206
            self.send_response(status)
            self._cors()
            self.send_header("Content-Type", ctype)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(end - start + 1))
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            if download_name:
                from urllib.parse import quote
                self.send_header("Content-Disposition", f"attachment; filename*=UTF-8''{quote(download_name)}")
            self.end_headers()
            with open(path, "rb") as f:
                f.seek(start)
                left = end - start + 1
                while left > 0:
                    chunk = f.read(min(256 * 1024, left))
                    if not chunk:
                        break
                    try:
                        self.wfile.write(chunk)
                    except (BrokenPipeError, ConnectionResetError):
                        return
                    left -= len(chunk)

        def _route(self):
            url = urlparse(self.path)
            parts = [unquote(p) for p in url.path.strip("/").split("/") if p]
            return parts, parse_qs(url.query)

        # ------------------------------------------------ verbs
        def do_OPTIONS(self):
            self.send_response(204)
            self._cors()
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_GET(self):
            parts, q = self._route()
            if not parts or parts == ["index.html"]:
                return self._send_file(WEB / "index.html")
            if parts[0] in ("app.webmanifest", "icon.svg") and len(parts) == 1:
                return self._send_file(WEB / parts[0])
            if parts[0] != "api":
                return self._error(404, "Not found")
            if parts[1:] == ["health"]:
                return self._json({
                    "ok": True, "app": "narrato-brain", "version": __version__,
                    "engine": lib.engine.name, "needsCode": bool(access_code),
                })
            if not self._authed(q):
                return
            if parts[1:] == ["voices"]:
                return self._json({
                    "engine": lib.engine.name, "default": lib.default_voice,
                    "voices": [v.__dict__ for v in lib.engine.voices()],
                })
            if parts[1:] == ["books"]:
                return self._json({"books": lib.list()})
            if len(parts) >= 3 and parts[1] == "books":
                book = lib.get(parts[2])
                folder = lib.folder_for(parts[2])
                if not book or not folder:
                    return self._error(404, "That book isn't here any more.")
                if len(parts) == 3:
                    return self._json(book)
                if len(parts) == 5 and parts[3] == "audio":
                    names = {c["file"] for c in book["chapters"] if c["file"]}
                    if parts[4] not in names:
                        return self._error(404, "That chapter isn't ready yet.")
                    dl = f"{book['title']} - {parts[4]}" if q.get("download") else None
                    return self._send_file(folder / parts[4], dl)
                if len(parts) == 4 and parts[3] == "zip":
                    return self._zip(book, folder)
                if len(parts) == 4 and parts[3] == "readalong":
                    if not (folder / "readalong.json").exists():
                        return self._error(404, "This book has no read-along file.")
                    return self._send_file(folder / "readalong.json")
            return self._error(404, "Not found")

        def _zip(self, book, folder: Path):
            tmp = Path(tempfile.gettempdir()) / f"narrato-{book['id']}.zip"
            with zipfile.ZipFile(tmp, "w", zipfile.ZIP_STORED) as z:
                for c in book["chapters"]:
                    if c["file"]:
                        z.write(folder / c["file"], f"{book['title']}/{c['file']}")
                if (folder / "playlist.m3u").exists():
                    z.write(folder / "playlist.m3u", f"{book['title']}/playlist.m3u")
                if (folder / "readalong.json").exists():
                    z.write(folder / "readalong.json", f"{book['title']}/readalong.json")
            try:
                self._send_file(tmp, f"{book['title']}.zip")
            finally:
                tmp.unlink(missing_ok=True)

        def do_PUT(self):
            parts, q = self._route()
            if parts != ["api", "books"]:
                return self._error(404, "Not found")
            if not self._authed(q):
                return
            name = (q.get("filename") or ["book.txt"])[0]
            name = Path(name.replace("\\", "/")).name or "book.txt"
            length = int(self.headers.get("Content-Length") or 0)
            if length <= 0:
                return self._error(400, "The file was empty.")
            if length > MAX_UPLOAD:
                return self._error(413, "That file is over 1 GB.")
            up = lib.root / ".uploads"
            up.mkdir(exist_ok=True)
            tmp = up / (uuid.uuid4().hex + Path(name).suffix.lower())
            with open(tmp, "wb") as f:
                left = length
                while left > 0:
                    chunk = self.rfile.read(min(1024 * 1024, left))
                    if not chunk:
                        break
                    f.write(chunk)
                    left -= len(chunk)
            from .extract import SUPPORTED
            if Path(name).suffix.lower() not in SUPPORTED:
                tmp.unlink(missing_ok=True)
                return self._error(415, "Send a PDF, EPUB, TXT, DOCX, Markdown or HTML file.")
            voice = (q.get("voice") or [None])[0]
            speed = float((q.get("speed") or ["1"])[0] or 1)
            speed = max(0.5, min(2.0, speed))
            return self._json(lib.add(name, tmp, voice, speed), 201)

        def do_POST(self):
            parts, q = self._route()
            if not self._authed(q):
                return
            if len(parts) == 4 and parts[:2] == ["api", "books"] and parts[3] == "retry":
                return self._json({"ok": lib.retry(parts[2])})
            return self._error(404, "Not found")

        def do_DELETE(self):
            parts, q = self._route()
            if not self._authed(q):
                return
            if len(parts) == 3 and parts[:2] == ["api", "books"]:
                return self._json({"ok": lib.delete(parts[2])})
            return self._error(404, "Not found")

    return Handler


def serve(lib: Library, host: str, port: int, access_code: str) -> ThreadingHTTPServer:
    httpd = ThreadingHTTPServer((host, port), make_handler(lib, access_code))
    httpd.daemon_threads = True
    return httpd
