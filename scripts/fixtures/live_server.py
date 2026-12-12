"""Loopback-only test process for smoke_live_playback.mjs. No user services or files."""

from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))


def main(base, adaptive=False):
    os.environ.update(DATA_DIR=str(base / "data"), MEDIA_ROOT=str(base / "media"), JZMEDIA_TOKEN="",
                      JZMEDIA_ENV="test", TMDB_API_KEY="", TMDB_READ_TOKEN="", ALLOW_SMB_MOUNT="0")
    import uvicorn
    from fastapi.responses import JSONResponse
    from app import store
    from app.live import catalog, sources, storage, gateway
    from app.main import app

    primary_failed = threading.Event()

    class Handler(SimpleHTTPRequestHandler):
        extensions_map = {**SimpleHTTPRequestHandler.extensions_map, ".ts": "video/mp2t",
                          ".m3u8": "application/vnd.apple.mpegurl"}

        def __init__(self, *args, **kwargs):
            super().__init__(*args, directory=str(base / "stream"), **kwargs)

        def log_message(self, *_args):
            pass

        def do_GET(self):
            if self.path == "/primary.m3u8":
                if primary_failed.is_set():
                    self.send_error(403)
                    return
                self.path = "/hd.m3u8" if adaptive else "/stream.m3u8"
            try:
                super().do_GET()
            except (BrokenPipeError, ConnectionResetError):
                pass  # A cancelled tune can interrupt an in-flight segment.

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as upstream:
        threading.Thread(target=upstream.serve_forever, daemon=True).start()
        port = upstream.server_port

        class LocalTargets(sources.MediaTargets):
            def __init__(self, sid, hosts, **kwargs):
                assert set(hosts) == {"live.invalid"}
                super().__init__(sid, hosts, resolver=lambda *_: ("127.0.0.1",), **kwargs)

            def _validate_address(self, value):
                if value != "127.0.0.1":
                    raise ValueError("fixture must remain local")
                return value

            def _canonical_url(self, address):
                result = super()._canonical_url(address)
                if result[3] != port:
                    raise ValueError("unexpected fixture port")
                return result

        sources.MediaTargets = LocalTargets
        store.init_db()
        playlist = f"""#EXTM3U
#EXTINF:-1,测试一台
http://live.invalid:{port}/master.m3u8
#EXTINF:-1,测试二台 (1080p)
http://live.invalid:{port}/primary.m3u8
#EXTINF:-1,测试二台 (720p)
http://live.invalid:{port}/stream.m3u8
"""
        storage.publish("src_" + "0" * 32, "隔离信号", "file", "", catalog.parse(playlist.encode()), activate=True)
        videos = base / "stream"
        videos.mkdir()
        (videos / "master.m3u8").write_text(
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=640x360\nstream.m3u8\n"
            + ("#EXT-X-STREAM-INF:BANDWIDTH=5200000,RESOLUTION=1920x1080\nhd.m3u8\n" if adaptive else ""))
        ffmpeg = shutil.which("ffmpeg") or next((ROOT / ".venv/lib").glob(
            "python*/site-packages/static_ffmpeg/bin/linux/ffmpeg"))
        size = "1920x1080" if adaptive else "640x360"
        command = [str(ffmpeg), "-nostdin", "-v", "error", "-filter_threads", "2", "-re", "-f", "lavfi",
                   "-i", f"testsrc2=s={size}:r=25", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000"]
        outputs = [("stream", "640:360", "1400k")]
        if adaptive:
            outputs.append(("hd", "1920:1080", "4400k"))
        for name, scale, bitrate in outputs:
            command += ["-map", "0:v", "-map", "1:a", "-vf", f"scale={scale}", "-c:v", "libx264",
                        "-preset", "ultrafast", "-b:v", bitrate, "-g", "25", "-sc_threshold", "0", "-threads", "2",
                        "-c:a", "aac", "-f", "hls", "-hls_time", "1", "-hls_list_size", "8", "-hls_flags",
                        "delete_segments+omit_endlist+temp_file", f"{name}.m3u8"]
        encoder = subprocess.Popen(command, cwd=videos)
        try:
            for _ in range(200):
                if all((videos / f"{name}5.ts").exists() for name, _, _ in outputs):
                    break
                if encoder.poll() is not None:
                    raise RuntimeError("FFmpeg exited early")
                time.sleep(0.1)
            else:
                raise RuntimeError("FFmpeg timed out")

            @app.middleware("http")
            async def stats(request, call_next):
                if request.url.path == "/api/fixture-live-stats":
                    return JSONResponse(gateway.registry.stats())
                if request.method == "POST" and request.url.path == "/api/fixture-live-fail":
                    # Keep the approved source and both successful checks intact.
                    # The real player must discover the outage at tune time.
                    primary_failed.set()
                    return JSONResponse({"primary_failed": True})
                return await call_next(request)

            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                print(json.dumps({"port": listener.getsockname()[1]}), flush=True)
                server = uvicorn.Server(uvicorn.Config(app, access_log=False, log_level="warning"))
                # Uvicorn re-raises the captured signal after graceful shutdown.
                # A Python handler lets finally stop the encoder and remove the fixture.
                signal.signal(signal.SIGTERM, lambda *_: setattr(server, "should_exit", True))
                server.run(sockets=[listener])
        finally:
            encoder.terminate()
            encoder.wait(timeout=10)
            upstream.shutdown()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="live-smoke-") as root:
        main(Path(root), adaptive="--adaptive" in sys.argv)
