"""Headless native-shell and save-bridge contracts (no GUI dependency)."""
import http.client
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from desktop_app import DesktopBridge, embedded_server, smoke_check


class NativeDesktopTests(unittest.TestCase):
    def test_embedded_server_lifecycle_and_origin(self):
        with tempfile.TemporaryDirectory() as home:
            with embedded_server(home) as server:
                port = server.actual_port
                self.assertGreater(port, 0)
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
                try:
                    conn.request("GET", "/api/state", headers={"Origin": f"http://127.0.0.1:{port}"})
                    response = conn.getresponse()
                    self.assertEqual(response.status, 200)
                    self.assertTrue(json.loads(response.read())["nativeDesktop"])
                    conn.request("GET", "/api/state", headers={"Origin": "http://example.com"})
                    response = conn.getresponse()
                    self.assertEqual(response.status, 403)
                    response.read()
                finally:
                    conn.close()
            with self.assertRaises(OSError):
                http.client.HTTPConnection("127.0.0.1", port, timeout=1).connect()

    def test_smoke(self):
        # Source-only tests can run with the standard-library interpreter.
        with patch("server.resolve_ffmpeg", return_value=("fixture-ffmpeg", "bundled")), \
                patch("local_asr.native_available", return_value=True), \
                patch("local_asr.StreamingModel.native_available", return_value=True):
            self.assertEqual(smoke_check(), 0)

    def test_save_bridge_and_cancel(self):
        with tempfile.TemporaryDirectory() as home, embedded_server(home) as server:
            bridge = DesktopBridge(server)
            bridge._window = Mock()
            artifact = Path(home)/"artifacts"/"example.mp4"
            artifact.write_bytes(b"fixture media")
            destination = Path(home)/"saved.mp4"
            mock_webview = SimpleNamespace(FileDialog=SimpleNamespace(SAVE=30))
            with patch.dict(sys.modules, {"webview": mock_webview}):
                bridge._window.create_file_dialog.return_value = (str(destination),)
                self.assertEqual(bridge.save_file(bridge._origin+"/media/artifacts/example.mp4", "clip.mp4"),
                                 {"ok": True})
                self.assertEqual(destination.read_bytes(), b"fixture media")
                bridge._window.create_file_dialog.assert_called_once_with(30, save_filename="clip.mp4")
                bridge._window.create_file_dialog.reset_mock()
                for bad in ("https://example.com/media/artifacts/example.mp4", "/config.json",
                            "/media/artifacts/../config.json", "/media/artifacts/%2e%2e",
                            "/media/artifacts/example.mp4?x=1", str(artifact),
                            "/media/artifacts/missing.mp4"):
                    self.assertFalse(bridge.save_file(bad, "bad.mp4")["ok"], bad)
                bridge._window.create_file_dialog.assert_not_called()
                bridge._window.create_file_dialog.return_value = None
                result = bridge.save_file("/media/artifacts/example.mp4", "cancel.mp4")
                self.assertEqual(result, {"ok": True, "cancelled": True})
                self.assertEqual(destination.read_bytes(), b"fixture media")


if __name__ == "__main__":
    unittest.main()
