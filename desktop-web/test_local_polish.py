"""Offline tests for model integrity, warm-process reuse and safe polish."""
import hashlib
import tempfile
import unittest
from unittest.mock import Mock, patch

import local_polish
from local_asr import AsrError
from test_local_asr import Response


class PolishTests(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        self.manager = local_polish.LocalPolishManager(home.name)
        self.addCleanup(self.manager.close)
        self.manager.files = (("fixture.gguf", 7, hashlib.sha256(b"fixture").hexdigest()),)
        self.manager.native_available = lambda: True

    def install(self):
        with patch("local_asr._open_model", return_value=Response(b"fixture")) as download:
            self.manager.start_download()
            self.manager._thread.join(5)
            download.assert_called_once()
        self.assertTrue(self.manager.status()["downloaded"])

    def test_rule_and_unavailable_fallback(self):
        text = "嗯那个帮我画一张就是说呃明天不对后天早上的橘猫"
        expected = "帮我画一张后天早上的橘猫"
        for mode in ("auto", "rule", "local_llm"):
            with patch.object(self.manager, "_request") as req:
                result = self.manager.polish(text, mode)
                self.assertEqual(result["engine"], "rule")
                self.assertEqual(result["rawText"], text)
                self.assertEqual(result["polishedText"], expected)
                req.assert_not_called()
        self.assertEqual(local_polish.rule_clean("那个孩子就是我的朋友"), "那个孩子就是我的朋友")
        with self.assertRaises(AsrError):
            self.manager.polish("你好", "invalid")

    def test_lifecycle_hash_and_delete_reinstall(self):
        with patch("local_asr._open_model", return_value=Response(b"notokay")):
            self.manager.start_download()
            self.manager._thread.join(5)
        self.assertFalse(self.manager.status()["downloaded"])
        self.assertIn("SHA-256", self.manager.status()["error"])
        self.install()
        self.assertFalse(self.manager.delete_model()["downloaded"])
        self.install()

    def test_warm_reuse_and_close(self):
        self.install()
        process = Mock()
        process.poll.return_value = None
        with patch("local_polish.resolve_llama", return_value="llama-server.exe"), \
                patch("local_polish.subprocess.Popen", return_value=process) as popen, \
                patch.object(self.manager, "_request", return_value={"status": "ok"}):
            self.assertTrue(self.manager.warmup()["running"])
            self.assertTrue(self.manager.warmup()["running"])
            popen.assert_called_once()
            args = popen.call_args.args[0]
            self.assertEqual(args[args.index("--host")+1], "127.0.0.1")
            self.assertIn("--jinja", args)
            self.manager.close()
            process.terminate.assert_called_once()
            self.assertFalse(self.manager.status()["running"])

    def test_llm_thinking_guard_and_hallucination_fallback(self):
        self.install()
        text = "嗯你能帮我看看需求吗"
        for answer, engine in [("<think>思考</think>你能帮我看看需求吗？", "qwen3-0.6b"),
                               ("请立即提交项目。", "rule"), ("", "rule"), ("你", "rule"),
                               ("你能帮我看看需求吗" * 10, "rule")]:
            reply = {"choices": [{"message": {"content": answer}, "finish_reason": "stop"}]}
            with patch.object(self.manager, "warmup", return_value={"running": True}), \
                    patch.object(self.manager, "_request", return_value=reply) as req:
                self.assertEqual(self.manager.polish(text)["engine"], engine)
                body = req.call_args.args[2]
                self.assertFalse(body["chat_template_kwargs"]["enable_thinking"])
                self.assertEqual(req.call_args.args[:2], ("POST", "/v1/chat/completions"))
