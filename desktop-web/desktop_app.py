"""Native Prism Task window and narrowly scoped file-manager bridge."""
import argparse
from contextlib import contextmanager
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading
from urllib.parse import urlsplit

from server import DesktopServer, MIME_EXT, NAME, data_home


class DesktopBridge:
    """Only save_file and open_data_dir are exposed to JavaScript."""

    def __init__(self, server):
        self._server = server
        self._origin = f"http://127.0.0.1:{server.actual_port}"
        self._window = None
        self._dialog_lock = threading.Lock()

    def _media_source(self, media_path):
        if not isinstance(media_path, str) or len(media_path) > 512:
            raise ValueError("Invalid media path")
        url = urlsplit(media_path)
        # Accept only root-relative media URLs or our exact loopback origin.
        if (url.scheme or url.netloc) and f"{url.scheme}://{url.netloc}" != self._origin:
            raise ValueError("Invalid media origin")
        match = re.fullmatch(r"/media/(artifacts|references|characters|voices|library)/([^/]+)", url.path)
        if not match or url.query or url.fragment or not NAME.fullmatch(match[2]):
            raise ValueError("Invalid media path")
        folder = self._server.store.home / match[1]
        source = folder / match[2]
        if (folder.resolve() != folder or source.resolve() != source or
                source.is_symlink() or not source.is_file() or
                source.suffix.lower() not in MIME_EXT.values()):
            raise ValueError("Invalid media file")
        return source

    def _save_name(self, source, suggested_name):
        name = suggested_name if isinstance(suggested_name, str) else ""
        name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name).strip(" .")
        name = re.sub("L" + "20", "媒体", name, flags=re.I)
        stem = Path(name).stem if Path(name).suffix else name
        stem = stem[:120].strip(" .")
        if not stem or re.fullmatch(r"(?i:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])", stem.split(".")[0]):
            stem = "prism-artifact"
        return stem + source.suffix

    def save_file(self, media_path, suggested_name):
        """Export a saved media file; the destination comes ONLY from the OS dialog."""
        try:
            import webview
            with self._dialog_lock:
                source = self._media_source(media_path)
                selected = self._window.create_file_dialog(
                    webview.FileDialog.SAVE, save_filename=self._save_name(source, suggested_name))
                if not selected:
                    return {"ok": True, "cancelled": True}
                destination = Path(selected if isinstance(selected, str) else selected[0])
                # Revalidate after the dialog in case history was cleared meanwhile.
                with self._server.store.lock:
                    source = self._media_source(media_path)
                    if destination.resolve() != source:
                        # Copy via a temporary sibling so an interrupted save cannot
                        # leave a partially overwritten file.
                        fd, temporary = tempfile.mkstemp(dir=destination.parent, suffix=".part")
                        try:
                            with os.fdopen(fd, "wb") as output, source.open("rb") as input_file:
                                shutil.copyfileobj(input_file, output)
                            os.replace(temporary, destination)
                        finally:
                            Path(temporary).unlink(missing_ok=True)
                return {"ok": True}
        except Exception:
            return {"ok": False, "error": "无法保存文件，请检查本机作品与保存位置。"}

    def open_data_dir(self):
        """Open exactly the configured data directory; no caller-supplied paths."""
        try:
            path = str(self._server.store.home)
            if sys.platform == "win32":
                os.startfile(path)
            else:
                command = "/usr/bin/open" if sys.platform == "darwin" else "xdg-open"
                subprocess.Popen([command, path], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            return {"ok": True}
        except OSError:
            return {"ok": False, "error": "无法打开本机数据目录。"}


@contextmanager
def embedded_server(home):
    server = DesktopServer(("127.0.0.1", 0), home, native=True)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    try:
        thread.start()
        yield server
    finally:
        if thread.is_alive():
            server.shutdown()
            thread.join()
        server.server_close()


def smoke_check():
    # Test only bundled resources and a disposable data home, never real keys.
    # A frozen check must succeed without a system FFmpeg or explicit override.
    if getattr(sys, "frozen", False):
        for key in ("FFMPEG_BIN", "IMAGEIO_FFMPEG_EXE"):
            os.environ.pop(key, None)
        os.environ["PATH"] = ""
    with tempfile.TemporaryDirectory(prefix="prism-smoke-") as home, embedded_server(home) as server:
        origin = f"http://127.0.0.1:{server.actual_port}"
        conn = http.client.HTTPConnection("127.0.0.1", server.actual_port, timeout=10)
        try:
            for path in ("/", "/app.js", "/audio-worklet.js", "/styles.css", "/vendor/katex/katex.min.js", "/vendor/katex/katex.min.css",
                         "/vendor/katex/fonts/KaTeX_Main-Regular.woff2", "/api/state"):
                conn.request("GET", path, headers={"Origin": origin})
                response = conn.getresponse()
                body = response.read()
                if response.status != 200 or not body:
                    raise RuntimeError("Embedded server smoke check failed")
                if path.startswith("/vendor/katex/"):
                    expected = {".js": "application/javascript", ".css": "text/css", ".woff2": "font/woff2"}[Path(path).suffix]
                    if not response.getheader("Content-Type", "").startswith(expected):
                        raise RuntimeError("Bundled KaTeX MIME smoke check failed")
                    if sys.stdout is not None:
                        print(f"KaTeX resource: {path} HTTP 200", flush=True)
                if path == "/api/state":
                    state = json.loads(body)
                    if not isinstance(state.get("config"), dict) or not state.get("nativeDesktop"):
                        raise RuntimeError("Invalid embedded server state")
                    if state.get("ffmpegAvailable") is not True or state.get("asr", {}).get("nativeAvailable") is not True:
                        raise RuntimeError("FFmpeg or native ASR smoke check failed")
                    if state.get("asr", {}).get("streamingNativeAvailable") is not True:
                        raise RuntimeError("Streaming ASR smoke check failed")
                    if sys.platform == "win32" and getattr(sys, "frozen", False) and state.get("polish", {}).get("nativeAvailable") is not True:
                        raise RuntimeError("Bundled polish runtime smoke check failed")
                    if getattr(sys, "frozen", False) and state.get("ffmpegSource") != "bundled":
                        raise RuntimeError("Bundled FFmpeg smoke check failed")
                    if sys.stdout is not None:
                        print(json.dumps({k: state[k] for k in ("ffmpegAvailable", "ffmpegSource", "asr", "polish")}), flush=True)
        finally:
            conn.close()
    return 0


def main():
    parser = argparse.ArgumentParser(description="Prism Task")
    parser.add_argument("--smoke-check", action="store_true")
    args = parser.parse_args()
    if args.smoke_check:
        return smoke_check()
    import webview

    with embedded_server(data_home()) as server:
        bridge = DesktopBridge(server)
        bridge._window = webview.create_window(
            "Prism Task", bridge._origin, js_api=bridge, width=1280, height=860,
            min_size=(900, 660), background_color="#101F2B", text_select=True)
        webview.settings["ALLOW_DOWNLOADS"] = True  # Also supports transient blob images.
        webview.settings["OPEN_EXTERNAL_LINKS_IN_BROWSER"] = False
        webview.start(gui="edgechromium" if sys.platform == "win32" else None,
                      private_mode=False, storage_path=str(server.store.home / "webview"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
