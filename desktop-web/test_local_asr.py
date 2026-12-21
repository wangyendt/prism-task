"""Offline ASR tests use tiny pinned-file fixtures, no network or production weights."""
import hashlib
import io
import base64
import array
import json
import math
import os
from pathlib import Path
import sys
import subprocess
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
import urllib.error
import wave

import local_asr
import server

FIXTURES = {"tokens.txt": b"fixture vocabulary", "model.int8.onnx": b"fixture weights"}
FILES = tuple((name, len(data), hashlib.sha256(data).hexdigest()) for name, data in FIXTURES.items())


def wav_bytes(rate=16000, frames=160):
    with io.BytesIO() as out:
        with wave.open(out, "wb") as wav:
            wav.setparams((1, 2, rate, 0, "NONE", "not compressed"))
            wav.writeframes(b"\x00\x40" * frames)
        return out.getvalue()


class Response(io.BytesIO):
    status = 200

    def __init__(self, data):
        super().__init__(data)
        self.headers = {"Content-Length": str(len(data))}


class LocalAsrTests(unittest.TestCase):
    def setUp(self):
        self.home = tempfile.TemporaryDirectory()
        self.addCleanup(self.home.cleanup)
        self.manager = local_asr.LocalAsrManager(self.home.name, lambda: "ffmpeg-exe")
        self.addCleanup(self.manager.delete_model)
        patches = [patch("local_asr.MODEL_FILES", FILES), patch("local_asr.native_available", return_value=True)]
        for p in patches:
            p.start()
            self.addCleanup(p.stop)

    def join(self):
        self.manager._thread.join(5)
        self.assertFalse(self.manager._thread.is_alive())

    def install(self):
        with patch("local_asr._open_model", side_effect=lambda url, _: Response(FIXTURES[url.rsplit('/',1)[-1]])) as download:
            self.manager.start_download()
            self.join()
            self.assertEqual(download.call_count, 2)
            self.assertTrue(all(call.args[0].startswith(local_asr.MODEL_URL) for call in download.call_args_list))
        status = self.manager.status()
        self.assertTrue(status["downloaded"])
        self.assertEqual(status["progress"], 100)
        self.assertEqual(status["totalBytes"], sum(map(len, FIXTURES.values())))
        self.assertTrue((self.manager.model_dir / local_asr.MARKER).is_file())
        self.assertFalse(list(self.manager.model_dir.glob("*.part")))

    def test_contract_matches_android(self):
        # Compare the original constants, not the patched fixtures used by the manager.
        original = Path(local_asr.__file__).read_text(encoding="utf-8")
        android = next((Path(__file__).parent.parent / "app").rglob("LocalAsrEngine.java")).read_text(encoding="utf-8")
        self.assertIn(local_asr.MODEL_URL, android)
        for value in ("239233841", "315894", "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                      "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"):
            self.assertIn(value, original)
            self.assertIn(value, android)

    def test_download_delete_and_reuse(self):
        self.install()
        with patch("local_asr._open_model") as download:
            self.assertTrue(self.manager.start_download()["downloaded"])
            download.assert_not_called()
        self.assertFalse(self.manager.delete_model()["downloaded"])
        self.assertFalse(self.manager.model_dir.exists())

    def test_bad_hash_rejected_and_partial_removed(self):
        with patch("local_asr._open_model", return_value=Response(b"x" * len(FIXTURES["tokens.txt"]))):
            self.manager.start_download()
            self.join()
        status = self.manager.status()
        self.assertFalse(status["downloaded"])
        self.assertIn("SHA-256", status["error"])
        self.assertFalse(list(self.manager.model_dir.glob("*.part")))
        self.assertFalse((self.manager.model_dir / "tokens.txt").exists())

    def test_cancel_and_restart(self):
        reading, resume = threading.Event(), threading.Event()
        class Slow(Response):
            def read1(self, size):
                reading.set()
                resume.wait(5)
                return self.read(size)
        with patch("local_asr._open_model", return_value=Slow(FIXTURES["tokens.txt"])) as download:
            self.manager.start_download()
            try:
                self.assertTrue(reading.wait(2))
                self.assertTrue(self.manager.start_download()["downloading"])
                self.assertTrue(self.manager.cancel_download()["cancelling"])
            finally:
                resume.set()
            self.join()
            download.assert_called_once()
        self.assertFalse(self.manager.status()["downloaded"])
        self.assertFalse(list(self.manager.model_dir.glob("*.part")))
        self.install()

    def test_pcm_transcription_cached_and_tamper_rejected(self):
        self.install()
        recognizer, stream = Mock(), Mock()
        recognizer.create_stream.return_value = stream
        stream.result.text = "  Hello，世界！  "
        with patch.dict(sys.modules, {"sherpa_onnx": SimpleNamespace(OfflineRecognizer=SimpleNamespace(from_sense_voice=Mock(return_value=recognizer)))}):
            factory = sys.modules["sherpa_onnx"].OfflineRecognizer.from_sense_voice
            with patch.object(self.manager, "ffmpeg_resolver", side_effect=AssertionError("PCM must bypass ffmpeg")):
                for _ in range(2):
                    result = self.manager.transcribe_bytes(wav_bytes(), "audio/wav")
                    self.assertEqual(result["text"], "Hello，世界！")
                    self.assertEqual(result["engine"], "sensevoice-small-int8")
                    self.assertGreaterEqual(result["seconds"], 0)
            factory.assert_called_once()
            self.assertEqual(factory.call_args.kwargs["language"], "zh")
            self.assertTrue(factory.call_args.kwargs["use_itn"])
            self.assertEqual(factory.call_args.kwargs["provider"], "cpu")
            stream.accept_waveform.assert_called_with(16000, [0.5] * 160)
            self.manager.transcribe_samples([.5]*160, "auto")
            self.manager.transcribe_samples([.5]*160, "zh")
            self.assertEqual(factory.call_count, 2)
            self.assertEqual(factory.call_args.kwargs["language"], "auto")
            with self.assertRaises(local_asr.AsrError):
                self.manager.transcribe_samples([.5], "en")
            (self.manager.model_dir / "tokens.txt").write_bytes(b"x" * len(FIXTURES["tokens.txt"]))
            with self.assertRaises(local_asr.AsrError):
                self.manager.transcribe_bytes(wav_bytes(), "audio/wav")
            self.assertFalse(self.manager.status()["downloaded"])

    def test_persistent_verified_signature_and_rehash(self):
        self.install()
        manager = local_asr.LocalAsrManager(self.home.name, lambda: None)
        marker = manager.model_dir / local_asr.MARKER
        self.assertEqual(set(json.loads(marker.read_text())["files"]), set(FIXTURES))
        with patch.object(manager, "_file_verified", wraps=manager._file_verified) as verify:
            manager.verify_ready()
            verify.assert_not_called()
            marker.write_text("corrupt")
            manager.verify_ready()
            self.assertEqual(verify.call_count, len(FILES))
            marker.unlink()
            manager.verify_ready()
            self.assertEqual(verify.call_count, 2*len(FILES))
            path = manager.model_dir / "tokens.txt"
            stat = path.stat()
            os.utime(path, ns=(stat.st_atime_ns, stat.st_mtime_ns+1000000000))
            manager.verify_ready()
            self.assertEqual(verify.call_count, 3*len(FILES))
            path.write_bytes(b"x"*len(FIXTURES["tokens.txt"]))
            with self.assertRaises(local_asr.AsrError):
                manager.verify_ready()
            self.assertFalse(marker.exists())

    def test_conversion_cap_and_cleanup(self):
        outputs = []
        def convert(cmd, **kwargs):
            self.assertEqual(cmd[0], "ffmpeg-exe")
            self.assertEqual(cmd[cmd.index("-ar") + 1], "16000")
            self.assertEqual(cmd[cmd.index("-ac") + 1], "1")
            self.assertIn("-protocol_whitelist", cmd)
            self.assertEqual(kwargs["timeout"], 90)
            inp, out = Path(cmd[cmd.index("-i") + 1]), Path(cmd[-1])
            self.assertTrue(inp.is_file())
            outputs.append(out)
            out.write_bytes(wav_bytes())
        with patch("local_asr.subprocess.run", side_effect=convert):
            self.assertEqual(self.manager._samples(wav_bytes(rate=44100), "audio/wav"), [0.5] * 160)
            for mime in ("audio/mpeg", "audio/mp4", "audio/aac", "audio/ogg", "audio/flac", "audio/webm", "audio/amr"):
                self.assertEqual(self.manager._samples(b"fixture", mime), [0.5] * 160)
        self.assertTrue(all(not p.parent.exists() for p in outputs))
        with self.assertRaisesRegex(local_asr.AsrError, "120"):
            self.manager._samples(wav_bytes(frames=16000 * 120 + 1), "audio/wav")
        with patch("local_asr.subprocess.run", side_effect=OSError):
            with self.assertRaises(local_asr.AsrError):
                self.manager._samples(b"invalid", "audio/mpeg")

    def test_native_unavailable(self):
        with patch("local_asr.native_available", return_value=False):
            self.assertFalse(self.manager.status()["nativeAvailable"])
            with self.assertRaises(local_asr.AsrError):
                self.manager.start_download()


class StreamingTests(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        self.sense = Mock()
        self.sense.status.return_value = {"downloaded": True}
        self.sessions = local_asr.StreamingSessionManager(home.name, self.sense)
        self.addCleanup(self.sessions.close)

    def test_online_endpoint_and_final(self):
        rec = Mock()
        rec.create_stream.side_effect = [Mock(), Mock(), Mock()]
        rec.is_ready.side_effect = [True, False, False, False]
        rec.get_result.side_effect = ["草稿", "第一段", "Hello"]
        rec.is_endpoint.side_effect = [False, True]
        self.sense.transcribe_samples.side_effect = ["第一段。", "Hello!"]
        with patch.object(self.sessions.model, "status", return_value={"downloaded": True}), \
                patch.object(self.sessions.model, "native_available", return_value=True), \
                patch.object(self.sessions.model, "recognizer", return_value=rec):
            sid = self.sessions.start_session()
            self.assertEqual(self.sessions.feed_chunk(sid, b"\0\x40"*100)["partialText"], "草稿")
            endpoint = self.sessions.feed_chunk(sid, b"\0\x40"*100)
            self.assertTrue(endpoint["segmentFinalized"])
            self.assertEqual(endpoint["committedText"], "第一段。")
            self.assertEqual(endpoint["partialText"], "")
            self.sense.transcribe_samples.assert_called_with([.5]*200, "zh")
            # Remaining PCM gets a final pass even if it hasn't reached a decode boundary.
            session = self.sessions._sessions[sid]
            session.pcm.extend(b"\0\x40"*20)
            session.peak = .5
            result = self.sessions.finish_session(sid)
            self.assertEqual(result["rawText"], "第一段。Hello!")
            self.assertEqual(result["mode"], "zipformer+sensevoice")
            self.assertNotIn(sid, self.sessions._sessions)

    def test_rolling_throttle_silence_finish_and_expire(self):
        self.sense.transcribe_samples.return_value = "你好。"
        sid = self.sessions.start_session()
        self.sessions.feed_chunk(sid, b"\0\x40"*3000)
        self.sense.transcribe_samples.assert_not_called()
        result = self.sessions.feed_chunk(sid, b"\0\x40"*6600)
        self.assertEqual(result["mode"], "sensevoice-rolling")
        self.assertEqual(result["partialText"], "你好。")
        final = self.sessions.feed_chunk(sid, b"\0\0"*19200)
        self.assertTrue(final["segmentFinalized"])
        self.assertEqual(self.sessions.finish_session(sid)["rawText"], "你好。")
        sid = self.sessions.start_session()
        self.sessions._sessions[sid].touched -= 181
        with self.assertRaises(local_asr.AsrError):
            self.sessions.feed_chunk(sid, b"\0\0")
        self.assertEqual(self.sessions.cancel_session(sid), {"ok": True})

    def test_unavailable_and_invalid_chunk(self):
        self.sense.status.return_value = {"downloaded": False}
        with self.assertRaises(local_asr.AsrError):
            self.sessions.start_session()
        for chunk in (b"", b"1", b"\0"*64002):
            with self.assertRaises(local_asr.AsrError):
                self.sessions.feed_chunk("invalid", chunk)

    def test_silent_online_endpoints_and_finish_never_decode_sensevoice(self):
        rec = Mock()
        rec.is_ready.return_value = False
        # Even if the online model reports text on silence, hide it.
        rec.get_result.return_value = "The."
        rec.is_endpoint.side_effect = [i % 20 == 19 for i in range(120)]
        self.sense.transcribe_samples.return_value = "This is."
        with patch.object(self.sessions.model, "status", return_value={"downloaded": True}), \
                patch.object(self.sessions.model, "native_available", return_value=True), \
                patch.object(self.sessions.model, "recognizer", return_value=rec):
            sid = self.sessions.start_session()
            endpoints = 0
            for i in range(60):  # 7.2 seconds, three endpoints
                raw = (b"\0\0" if i < 30 else b"\x20\0") * 1920
                result = self.sessions.feed_chunk(sid, raw)
                endpoints += result["segmentFinalized"]
                self.assertEqual((result["committedText"], result["partialText"]), ("", ""))
                self.assertLess(result["peak"], .005)
                self.assertFalse(result["speechDetected"])
            self.assertEqual(endpoints, 3)
            self.sessions.feed_chunk(sid, b"\0\0"*1920)
            self.assertEqual(self.sessions.finish_session(sid)["rawText"], "")
            self.sense.transcribe_samples.assert_not_called()

    def test_silent_rolling_endpoints_and_finish(self):
        self.sense.transcribe_samples.return_value = "The."
        sid = self.sessions.start_session("auto")
        endpoints = 0
        for i in range(61):
            result = self.sessions.feed_chunk(sid, (b"\0\0" if i < 20 else b"\x60\0")*1920)
            self.assertEqual((result["committedText"], result["partialText"]), ("", ""))
            endpoints += result["segmentFinalized"]
        self.assertEqual(endpoints, 3)
        self.assertEqual(self.sessions.finish_session(sid)["rawText"], "")
        self.sense.transcribe_samples.assert_not_called()

    def test_trim_normalize_and_language(self):
        rate = local_asr.RATE
        quiet = [.03 * math.sin(2*math.pi*440*i/rate) for i in range(rate//2)]
        samples = [0.] * rate + quiet + [0.] * rate
        out = local_asr.prepare_speech(samples)
        margin = int(rate*.15)
        self.assertEqual(len(out), len(quiet)+2*margin)
        self.assertEqual(out[:margin], [0.]*margin)
        self.assertEqual(out[-margin:], [0.]*margin)
        self.assertAlmostEqual(max(out), .24, places=6)  # 8x limit
        self.assertEqual(out[margin:-margin], [x*8 for x in quiet])
        loud = local_asr.prepare_speech([0.]*rate+[.1]*rate+[0.]*rate)
        self.assertAlmostEqual(max(loud), .6)
        self.assertEqual(local_asr.speech_activity([.009]*320), (.009, 320))
        self.sense.transcribe_samples.return_value = "你好"
        sid = self.sessions.start_session("auto")
        self.sessions.feed_chunk(sid, b"\0\x04"*3200)
        self.assertEqual(self.sessions.finish_session(sid)["rawText"], "你好")
        self.assertEqual(self.sense.transcribe_samples.call_args.args[1], "auto")

    def test_warmup_nonblocking_and_both_models(self):
        entered, release = threading.Event(), threading.Event()
        def load():
            entered.set()
            release.wait(5)
        with patch.object(self.sessions.model, "status", return_value={"downloaded": True}), \
                patch.object(self.sessions.model, "native_available", return_value=True), \
                patch.object(self.sessions.model, "recognizer", side_effect=load) as online:
            worker = None
            try:
                self.assertTrue(self.sessions.warmup()["warming"])
                self.assertTrue(entered.wait(2))
                self.assertTrue(self.sessions.warmup()["warming"])
                worker = self.sessions._warm_thread
                self.assertTrue(worker.is_alive())
            finally:
                release.set()
                if worker is not None:
                    worker.join(5)
            online.assert_called_once_with()
            self.sense.recognizer.assert_called_once_with("zh")


class RealChineseAudioTests(unittest.TestCase):
    def test_padded_quiet_chinese_with_native_models(self):
        # An optional real-model regression, requiring only already installed
        # pinned weights and a local Windows Chinese TTS voice. No downloads.
        if not local_asr.native_available() or not local_asr.streaming_native_available():
            self.skipTest("native sherpa-onnx unavailable")
        if sys.platform != "win32":
            self.skipTest("local Windows Chinese TTS voice required")
        home = server.data_home()
        sense = local_asr.LocalAsrManager(home, lambda: None)
        sessions = local_asr.StreamingSessionManager(home, sense)
        self.addCleanup(sessions.close)
        self.addCleanup(sense.close)
        if not sense.status()["downloaded"] or not sessions.model.status()["downloaded"]:
            self.skipTest("pinned ASR model files not installed")
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)/"zh.wav"
            script = """
            $ErrorActionPreference = 'Stop'
            Add-Type -AssemblyName System.Speech
            $s = New-Object System.Speech.Synthesis.SpeechSynthesizer
            $v = $s.GetInstalledVoices() | Where-Object { $_.Enabled -and $_.VoiceInfo.Culture.Name -eq 'zh-CN' } | Select-Object -First 1
            if (!$v) { exit 3 }
            $s.SelectVoice($v.VoiceInfo.Name)
            $format = New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(16000, 'Sixteen', 'Mono')
            $s.SetOutputToWaveFile('PATH', $format)
            $s.Speak('今天的风景真不错')
            $s.Dispose()
            """.replace("PATH", str(path).replace("'", "''"))
            encoded = base64.b64encode(script.encode("utf-16le")).decode("ascii")
            result = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded],
                                    capture_output=True, timeout=30)
            if result.returncode == 3:
                self.skipTest("no installed Chinese TTS voice")
            self.assertEqual(result.returncode, 0, result.stderr.decode(errors="replace"))
            speech = local_asr._pcm16_wav(path.read_bytes())
        self.assertTrue(speech)
        rate = local_asr.RATE
        gain = .08 / max(map(abs, speech))
        samples = [0.]*(3*rate) + [x*gain for x in speech] + [0.]*(3*rate)
        pcm = array.array("h", (round(x*32767) for x in samples))
        if sys.byteorder != "little":
            pcm.byteswap()
        raw = pcm.tobytes()
        sid = sessions.start_session()
        for pos in range(0, len(raw), 3840):
            preview = sessions.feed_chunk(sid, raw[pos:pos+3840])
            for bad in ("The.", "攴?", "This is."):
                self.assertNotIn(bad, preview["text"])
        result = sessions.finish_session(sid)
        self.assertEqual(result["mode"], "zipformer+sensevoice")
        text = result["rawText"]
        print(f"\nNative Chinese padded speech result: {text!r}", flush=True)
        self.assertIn("今天的风景真不错", text)
        for bad in ("The.", "攴?", "This is."):
            self.assertNotIn(bad, text)
        with patch.object(sense, "transcribe_samples", wraps=sense.transcribe_samples) as infer:
            sid = sessions.start_session()
            endpoints = 0
            for i in range(65):  # 7.8 seconds of actual Zipformer silence/low noise
                result = sessions.feed_chunk(sid, (b"\0\0" if i < 32 else b"\x20\0")*1920)
                self.assertEqual((result["committedText"], result["partialText"]), ("", ""))
                endpoints += result["segmentFinalized"]
            self.assertGreaterEqual(endpoints, 2)
            self.assertEqual(sessions.finish_session(sid)["rawText"], "")
            infer.assert_not_called()


class ModelTransportTests(unittest.TestCase):
    def test_https_redirect_and_no_credentials(self):
        response = Response(b"fixture")
        redirect = urllib.error.HTTPError(local_asr.MODEL_URL, 302, "redirect", {"Location": "https://cdn.example/model"}, None)
        opener = Mock()
        opener.open.side_effect = [redirect, response]
        with patch("local_asr.urllib.request.build_opener", return_value=opener):
            self.assertIs(local_asr._open_model(local_asr.MODEL_URL, threading.Event()), response)
        for call in opener.open.call_args_list:
            req = call.args[0]
            self.assertEqual(req.get_header("Accept-encoding"), "identity")
            self.assertIsNone(req.get_header("Authorization"))
            self.assertIsNone(req.get_header("Cookie"))
        self.assertEqual(opener.open.call_args_list[1].args[0].full_url, "https://cdn.example/model")

    def test_insecure_redirect_and_redirect_limit(self):
        for target, calls in (("http://cdn.example/model", 1), ("https://user@cdn.example/model", 1), ("https://cdn.example/model", 6)):
            opener = Mock()
            opener.open.side_effect = lambda req, **_: (_ for _ in ()).throw(
                urllib.error.HTTPError(req.full_url, 302, "redirect", {"Location": target}, None))
            with patch("local_asr.urllib.request.build_opener", return_value=opener):
                with self.assertRaises(local_asr.AsrError):
                    local_asr._open_model(local_asr.MODEL_URL, threading.Event())
            self.assertEqual(opener.open.call_count, calls)


class FfmpegTests(unittest.TestCase):
    def test_resolver_order_and_sources(self):
        with tempfile.TemporaryDirectory() as home:
            package = Path(home) / "imageio_ffmpeg"
            binary = package / "binaries" / "ffmpeg.exe"
            binary.parent.mkdir(parents=True)
            paths = [Path(home) / "override.exe", Path(home) / "system.exe", binary]
            for path in paths:
                path.write_bytes(b"fixture")
                path.chmod(0o700)
            fake = SimpleNamespace(__file__=str(package / "__init__.py"), get_ffmpeg_exe=Mock(return_value=str(binary)))
            with patch.dict(sys.modules, {"imageio_ffmpeg": fake}), patch.dict(os.environ, {"FFMPEG_BIN":str(paths[0])}), patch("server.shutil.which", return_value=str(paths[1])) as which:
                self.assertEqual(server.resolve_ffmpeg(with_source=True), (str(paths[0]), "system"))
                which.assert_not_called()
                os.environ["FFMPEG_BIN"] = str(Path(home)/"missing.exe")
                self.assertEqual(server.resolve_ffmpeg(with_source=True), (str(paths[1]), "system"))
                fake.get_ffmpeg_exe.assert_not_called()
                which.return_value = None
                self.assertEqual(server.resolve_ffmpeg(with_source=True), (str(binary), "bundled"))
                fake.get_ffmpeg_exe.side_effect = RuntimeError
                self.assertEqual(server.resolve_ffmpeg(with_source=True), (None, "none"))


if __name__ == "__main__":
    unittest.main()
