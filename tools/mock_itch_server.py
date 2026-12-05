#!/usr/bin/env python3
"""Local itch.io v2 API test server for device TCK & live Y700 E2E verification.

Serves real itch.io JSON schemas (/profile, /profile/owned-keys, /games/<id>/uploads,
/uploads/<id>/download), valid PNG covers, and Windows ZIP packages with HTTP Range
support + an optional throttled archive for PAUSE/RESUME and mid-download `am kill` tests.

Usage:
  python3 tools/mock_itch_server.py --port 18080 --exe /path/to/demo.exe
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
import struct
import time
import urllib.parse
import zipfile
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

API_KEY = "amphora-itch-test-key"


def make_png(rgba: tuple[int, int, int, int], width: int = 32, height: int = 32) -> bytes:
    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    raw = b"".join(b"\x00" + bytes(rgba) * width for _ in range(height))
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b"")


def build_zip(entries: dict[str, bytes]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_STORED) as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
    return buf.getvalue()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--exe", default="", help="Optional real Windows .exe to package into Game #1001")
    parser.add_argument("--slow-kb", type=int, default=1024, help="Size in KB for slow-demo ZIP (Game #1002)")
    parser.add_argument("--slow-delay-ms", type=int, default=20, help="Per-16KB throttle on slow-demo download")
    args = parser.parse_args()

    if args.exe and os.path.isfile(args.exe):
        with open(args.exe, "rb") as f:
            exe_bytes = f.read()
        exe_name = os.path.basename(args.exe)
    else:
        exe_bytes = b"MZ" + b"\x00" * 4094
        exe_name = "demo.exe"

    fast_zip = build_zip({
        f"Demo/{exe_name}": exe_bytes,
        "Demo/Data/readme.txt": b"Amphora itch.io plugin test\n",
        "Demo/data/extra.txt": b"Case-folding check\n",
        "Demo/UnityCrashHandler64.exe": b"MZ" + b"\x00" * 510,
    })
    slow_zip = build_zip({
        f"SlowDemo/{exe_name}": exe_bytes,
        "SlowDemo/assets.bin": bytes(i % 251 for i in range(args.slow_kb * 1024)),
    })
    cover_fast = make_png((0x3D, 0x7E, 0xFF, 0xFF))
    cover_slow = make_png((0xFA, 0x5C, 0x5C, 0xFF))

    fast_md5 = hashlib.md5(fast_zip).hexdigest()
    slow_md5 = hashlib.md5(slow_zip).hexdigest()
    range_hits = {"fast": 0, "slow": 0}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *a: object) -> None:
            print(f"[mock-itch] {self.address_string()} {fmt % a}", flush=True)

        def send_json(self, code: int, obj: dict) -> None:
            data = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def check_auth(self) -> bool:
            if self.headers.get("Authorization") != f"Bearer {API_KEY}":
                self.send_json(401, {"errors": ["invalid key"]})
                return False
            return True

        def base_url(self) -> str:
            host = self.headers.get("Host") or f"{args.host}:{args.port}"
            return f"http://{host}"

        def send_bytes(self, data: bytes, content_type: str, key: str | None = None, delay_ms: int = 0) -> None:
            rng = self.headers.get("Range")
            start = 0
            if rng and rng.startswith("bytes="):
                start = int(rng[6:].split("-")[0] or "0")
                if key:
                    range_hits[key] += 1
            if start >= len(data):
                start = 0
            slice_data = data[start:]
            if start > 0:
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {start}-{len(data) - 1}/{len(data)}")
            else:
                self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(len(slice_data)))
            self.end_headers()
            try:
                if delay_ms <= 0:
                    self.wfile.write(slice_data)
                else:
                    step = 16 * 1024
                    for off in range(0, len(slice_data), step):
                        self.wfile.write(slice_data[off : off + step])
                        self.wfile.flush()
                        time.sleep(delay_ms / 1000.0)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            path = parsed.path
            qs = urllib.parse.parse_qs(parsed.query)

            if path == "/_stats":
                self.send_json(200, {"range_hits": range_hits})
                return
            if path == "/covers/1001.png":
                self.send_bytes(cover_fast, "image/png")
                return
            if path == "/covers/1002.png":
                self.send_bytes(cover_slow, "image/png")
                return
            if path == "/cdn/fast.zip":
                self.send_bytes(fast_zip, "application/zip", key="fast")
                return
            if path == "/cdn/slow.zip":
                self.send_bytes(slow_zip, "application/zip", key="slow", delay_ms=args.slow_delay_ms)
                return

            if not self.check_auth():
                return

            b = self.base_url()
            games = {
                1001: {
                    "id": 1001,
                    "title": "Amphora Demo",
                    "short_text": "Fast 64-bit Windows verification build with case-folded data.",
                    "url": "https://itch.io/amphora-demo",
                    "min_price": 0,
                    "p_windows": True,
                    "cover_url": f"{b}/covers/1001.png",
                    "user": {"display_name": "Amphora Test"},
                },
                1002: {
                    "id": 1002,
                    "title": "Slow Resumable Demo",
                    "short_text": "1 MB throttled Windows package for pause and crash-resume tests.",
                    "url": "https://itch.io/slow-demo",
                    "min_price": 0,
                    "p_windows": True,
                    "cover_url": f"{b}/covers/1002.png",
                    "user": {"display_name": "Amphora Test"},
                },
                1003: {
                    "id": 1003,
                    "title": "Linux Only Title",
                    "short_text": "Non-Windows title verifying greyed-out state.",
                    "url": "https://itch.io/linux-only",
                    "min_price": 0,
                    "p_windows": False,
                    "cover_url": f"{b}/covers/1001.png",
                    "user": {"display_name": "Amphora Test"},
                },
            }

            if path == "/profile":
                self.send_json(200, {"user": {"id": 42, "username": "amphora_tester", "display_name": "Amphora Tester"}})
            elif path == "/profile/owned-keys":
                page = int(qs.get("page", ["1"])[0])
                if page == 1:
                    self.send_json(200, {
                        "per_page": 50,
                        "owned_keys": [
                            {"id": 9001, "game_id": 1001, "game": games[1001]},
                            {"id": 9002, "game_id": 1002, "game": games[1002]},
                            {"id": 9003, "game_id": 1003, "game": games[1003]},
                        ],
                    })
                else:
                    self.send_json(200, {"per_page": 50, "owned_keys": []})
            elif path == "/profile/collections":
                self.send_json(200, {"collections": []})
            elif path == "/profile/games":
                self.send_json(200, {"games": []})
            elif path == "/search/games":
                q = qs.get("query", [""])[0].lower()
                matched = [g for g in games.values() if q in g["title"].lower() or q in g["short_text"].lower()]
                self.send_json(200, {"page": 1, "per_page": 50, "games": matched})
            elif path.startswith("/games/") and path.endswith("/uploads"):
                gid = int(path.split("/")[2])
                if gid == 1001:
                    self.send_json(200, {
                        "uploads": [{
                            "id": 5001,
                            "filename": "amphora-demo-win.zip",
                            "display_name": "Windows x64",
                            "size": len(fast_zip),
                            "md5_hash": fast_md5,
                            "p_windows": True,
                        }],
                    })
                elif gid == 1002:
                    self.send_json(200, {
                        "uploads": [{
                            "id": 5002,
                            "filename": "slow-demo-win.zip",
                            "display_name": "Windows x64 (Large)",
                            "size": len(slow_zip),
                            "md5_hash": slow_md5,
                            "p_windows": True,
                        }],
                    })
                else:
                    self.send_json(200, {"uploads": []})
            elif path.startswith("/games/"):
                gid = int(path.split("/")[2])
                if gid in games:
                    self.send_json(200, {"game": games[gid]})
                else:
                    self.send_json(404, {"errors": ["invalid game"]})
            elif path == "/uploads/5001/download":
                self.send_json(200, {"url": f"{b}/cdn/fast.zip"})
            elif path == "/uploads/5002/download":
                self.send_json(200, {"url": f"{b}/cdn/slow.zip"})
            else:
                self.send_json(404, {"errors": ["not found"]})

    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"[mock-itch] listening on http://{args.host}:{args.port} (exe={exe_name}, fast={len(fast_zip)}B, slow={len(slow_zip)}B)", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
