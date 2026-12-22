"""Local HTTP integration tests using simulated HTTPS gateways."""
import base64
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
import urllib.error

import server


PNG = b"\x89PNG\r\n\x1a\nfixture-image"
VIDEO = b"fixture-video-data"
AUDIO = b"RIFF-fixture-audio"
def b64(data):
    return base64.b64encode(data).decode()


class Gateway:
    def __init__(self):
        self.calls = []
        self.jobs = {}
        self.artifact_links = {}
        self.override = None

    def __call__(self, url, method, token, body=None, expected=200, limit=8*server.MIB, destination=None, on_upload=None, on_download=None, resume=False):
        self.calls.append((url, method, token, body, expected))
        if on_upload:
            total = len(server.pack_json(body))
            on_upload(total, total)
        if self.override is not None:
            result, self.override = self.override, None
            return result
        if "/v1/models" in url:
            return {"source": "fixture", "updatedAt": "now", "stale": False, "models": [
                {"id": "model-id", "displayName": "测试模型", "reasoningLevels": ["low", "high"],
                 "defaultReasoning": "low", "inputModalities": ["text", "image"]}]}
        if url.endswith("/v1/catalog"):
            return {"version": "test", "tasks": {"image.flux": {"enabled": True}},
                    "routes": {"text_to_image": {"flux": "image.flux"}}, "upscale_modes": ["restore", "alternate", "fast"]}
        if url.endswith("/v1/llm/models"):
            return {"models": [{"id": "local-model", "repo": "fixture/model", "gpus_required": 1,
                                "ready": True, "runnable": True}]}
        if method == "POST" and url.endswith(("/v1/text", "/v1/image", "/v1/jobs", "/v1/extract/video")):
            assert expected == 202
            job_id = "job_" + str(len(self.jobs))
            job_url = url.split("/v1/")[0]+"/v1/jobs/"+job_id
            self.jobs[job_url] = {"status": "running"}
            return {"jobId": job_id, "statusUrl": "/v1/jobs/"+job_id, "status": "queued"}
        if url.endswith("/cancel"):
            self.jobs[url.removesuffix("/cancel")] = {"status": "cancelled"}
            return {"status": "cancelled"}
        if destination:
            raw = self.artifact_links[url]
            destination.write_bytes(raw)
            if on_download:
                on_download(len(raw), len(raw))
            return len(raw)
        return self.jobs[url]

    def complete(self, job, mime=None, data=None, text=None, **extra):
        result = dict(extra)
        if text is not None:
            result["text"] = text
        if mime:
            url = job["statusUrl"]+"/artifacts/0"
            self.artifact_links[url] = data
            if job["kind"] == "codex":
                result["artifacts"] = [{"kind":"image", "mimeType":mime, "downloadUrl":url}]
            else:
                result["artifacts"] = [{"index":0, "mime":mime, "size":len(data), "url":url}]
        self.jobs[job["statusUrl"]] = {"status":"completed","stage":"completed","result":result}


class Integration(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = Path(self.tmp.name)
        self.gateway = Gateway()
        self.server = server.make_server(self.home, 0, transport=self.gateway)
        self.port = self.server.server_port
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
        self.tmp.cleanup()

    def request(self, path, body=None, method=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        try:
            method = method or ("GET" if body is None else "POST")
            payload = None if body is None else json.dumps(body).encode()
            h = {"Content-Type":"application/json"} if method in {"POST","PUT","DELETE"} else {}
            h.update(headers or {})
            conn.request(method, path, payload, h)
            r = conn.getresponse()
            return r.status, dict(r.getheaders()), r.read()
        finally:
            conn.close()

    def api(self, route, body=None, method=None, status=200, headers=None, settle=True):
        code, _, raw = self.request("/api/"+route, body, method, headers)
        submission = route in {"codex/submit", "media/submit", "media/extract"} or route.endswith(("/retry", "/upscale-chain"))
        self.assertEqual(202 if status == 200 and submission else status, code, raw)
        job = json.loads(raw)
        if settle and job.get("status") in server.TRANSFERS:
            return self.settle(job)
        return job

    def settle(self, job):
        deadline = time.monotonic() + 5
        while job["status"] in server.TRANSFERS:
            self.assertLess(time.monotonic(), deadline, "transfer did not settle")
            time.sleep(.01)
            # Read state without initiating any upstream poll.
            with self.server.store.lock:
                job = self.server.store.public_job(self.server.store.find(job["localId"]))
        return job

    def configure(self):
        self.api("settings/codex", {"codexToken":"codex-fixture-private"})
        self.api("settings/media", {"mediaToken":"media-fixture-private","studioToken":"studio-fixture-private"})
        return self.api("settings/llm", {"llmReuseMedia":False,"llmBase":"https://local.example/service",
                                         "llmToken":"llm-fixture-private"})

    def wait_for(self, predicate):
        deadline = time.monotonic() + 5
        while True:
            value = predicate()
            if value:
                return value
            self.assertLess(time.monotonic(), deadline, "inline extraction did not settle")
            time.sleep(.02)

    def inline_begin(self):
        initial = self.api("extract/inline", {"text":"分享 https://v.douyin.com/example/"}, status=202)
        self.assertEqual("running", initial["status"])
        self.assertRegex(initial["id"], r"^[a-f0-9]{32}$")
        self.assertNotIn("token", json.dumps(initial))
        route = "extract/inline/" + initial["id"]
        url = self.wait_for(lambda: next(iter(self.gateway.jobs), None))
        return route, url

    def inline_wait(self, route, status):
        def poll():
            result = self.api(route, settle=False)
            return result if result["status"] == status else None
        return self.wait_for(poll)

    def assert_no_inline_history(self):
        self.assertEqual([], self.server.store.jobs)
        self.assertEqual([], self.api("state")["jobs"])
        self.assertEqual([], json.loads((self.home/"jobs.json").read_text(encoding="utf-8")))
        self.assertEqual([], list((self.home/"artifacts").iterdir()))

    def test_inline_extraction_lifecycle_and_streamed_progress(self):
        self.configure()
        self.api("extract/inline", {"text":"  "}, status=400)
        route, url = self.inline_begin()
        # Pause the streaming download after its first bytes are visible.
        download_started, finish = threading.Event(), threading.Event()
        def transport(*args, **kwargs):
            if kwargs.get("destination"):
                path = kwargs["destination"]
                progress = kwargs["on_download"]
                with path.open("wb") as file:
                    file.write(VIDEO[:4])
                    progress(4, len(VIDEO))
                    download_started.set()
                    if not finish.wait(4):
                        raise RuntimeError("test download stalled")
                    file.write(VIDEO[4:])
                    progress(len(VIDEO), len(VIDEO))
                return len(VIDEO)
            return self.gateway(*args, **kwargs)
        self.server.store.transport = transport
        self.gateway.complete({"statusUrl":url,"kind":"extract"}, "video/mp4", VIDEO)
        try:
            self.assertTrue(download_started.wait(4))
            current = self.api(route, settle=False)
            self.assertEqual(("downloading", 4, len(VIDEO)), (current["status"],current["transferBytes"],current["transferTotal"]))
            self.assertEqual(404, self.request("/api/"+route+"/file")[0])
            self.assert_no_inline_history()
        finally:
            finish.set()
        completed = self.inline_wait(route, "completed")
        self.assertEqual(len(VIDEO), completed["size"])
        self.assertEqual("/api/"+route+"/file", completed["url"])
        self.assertEqual("video/mp4", completed["mime"])
        code, headers, raw = self.request(completed["url"])
        self.assertEqual((200, "video/mp4", VIDEO), (code,headers["Content-Type"],raw))
        self.wait_for(lambda: not list((self.home/"tmp-extract").iterdir()))
        self.api(route, method="DELETE")
        self.api(route, status=404)
        self.assertEqual({}, self.server.store.inline_extracts)
        self.assert_no_inline_history()

    def test_inline_cancel_cleans_download_and_cancels_active_upstream(self):
        self.configure()
        route, url = self.inline_begin()
        self.assertEqual("cancelled", self.api(route+"/cancel", {})["status"])
        self.wait_for(lambda: self.gateway.jobs[url]["status"] == "cancelled")
        self.api(route, method="DELETE")
        route, url = self.inline_begin()
        # Select the newly submitted upstream job.
        url = self.wait_for(lambda: list(self.gateway.jobs)[1] if len(self.gateway.jobs)>1 else None)
        started, finish = threading.Event(), threading.Event()
        def transport(*args, **kwargs):
            if kwargs.get("destination"):
                with kwargs["destination"].open("wb") as file:
                    file.write(VIDEO[:4])
                    kwargs["on_download"](4,len(VIDEO))
                    started.set()
                    finish.wait(4)
                    kwargs["on_download"](5,len(VIDEO))
                return len(VIDEO)
            return self.gateway(*args, **kwargs)
        self.server.store.transport = transport
        self.gateway.complete({"statusUrl":url,"kind":"extract"}, "video/mp4", VIDEO)
        try:
            self.assertTrue(started.wait(4))
            self.assertEqual("cancelled", self.api(route+"/cancel", {})["status"])
            self.api(route, method="DELETE")
        finally:
            finish.set()
        self.wait_for(lambda: not list((self.home/"tmp-extract").iterdir()))
        self.assertEqual({}, self.server.store.inline_extracts)
        self.assert_no_inline_history()

    def test_inline_blocked_mapping_and_expiration(self):
        self.configure()
        route, url = self.inline_begin()
        code = "EXTRACT_CHALLENGE_OR_BLOCKED"
        expected = "抖音限制了无登录自动提取（需要登录或验证），请先在抖音保存视频后直接导入"
        self.gateway.jobs[url] = {"status":"failed","result":{"error":{"code":code,"details":{"text":"private"}}}}
        failed = self.inline_wait(route, "failed")
        self.assertEqual((code,expected),(failed["errorCode"],failed["errorMessage"]))
        self.assert_no_inline_history()
        self.api(route, method="DELETE")
        with patch.object(server,"INLINE_EXTRACT_TTL", .2):
            route, _ = self.inline_begin()
            self.wait_for(lambda: not self.server.store.inline_extracts)
        self.assertEqual([], list((self.home/"tmp-extract").iterdir()))
        self.assert_no_inline_history()

    def test_inline_cancel_before_upstream_acceptance(self):
        self.api("extract/inline", {"text":"share"}, status=400)
        self.configure()
        accepted, release = threading.Event(), threading.Event()
        def transport(url, method, token, *args, **kwargs):
            if method == "POST" and url.endswith("/v1/extract/video"):
                accepted.set()
                release.wait(4)
            return self.gateway(url,method,token,*args,**kwargs)
        self.server.store.transport = transport
        initial = self.api("extract/inline", {"text":"share"}, status=202)
        route = "extract/inline/"+initial["id"]
        try:
            self.assertTrue(accepted.wait(4))
            self.api(route+"/cancel", {})
            self.api(route, method="DELETE")
        finally:
            release.set()
        self.wait_for(lambda: any(j["status"]=="cancelled" for j in self.gateway.jobs.values()))
        self.assertEqual(404,self.request("/api/extract/inline/not-an-id/file")[0])
        self.assertEqual({},self.server.store.inline_extracts)
        self.assert_no_inline_history()

    def test_legacy_extract_failure_mapping(self):
        self.configure()
        for code, expected in server.EXTRACT_ERRORS.items():
            job = self.api("media/extract", {"text":"share"})
            self.gateway.jobs[job["statusUrl"]] = {"status":"failed","result":{"error":{"code":code}}}
            failed = self.api("jobs/"+job["localId"]+"/poll", {})
            self.assertEqual(expected, failed["errorMessage"])
            self.assertEqual(code, failed["result"]["errorCode"])
            # Old history often stored a generic description.
            with self.server.store.lock:
                stored = self.server.store.find(job["localId"])
                stored["errorMessage"] = stored["result"]["errorMessage"] = "旧描述"
            self.assertEqual(expected,self.api("state")["jobs"][0]["errorMessage"])

    def codex(self, mode="image", **extra):
        return self.api("codex/submit", {"mode":mode,"prompt":"画一个棱镜","model":"model-id",
                        "effort":"high","size":"1024x1536","quality":"high",
                        "images":[{"name":"ref.png","mimeType":"image/png","dataBase64":b64(PNG)}], **extra})

    def test_codex_instructions_trim_forward_and_exact_replay(self):
        self.configure()
        instructions = "保持场景连续性。\n只输出 JSON。"
        for mode in ("text", "vision", "image"):
            with self.subTest(mode=mode):
                job = self.codex(mode, instructions="  "+instructions+"\n ")
                url, _, _, wire, _ = self.gateway.calls[-1]
                self.assertTrue(url.endswith("/v1/image" if mode == "image" else "/v1/text"))
                self.assertEqual(instructions, wire["instructions"])
                self.assertEqual(instructions, job["retry"]["instructions"])
                self.assertEqual(b64(PNG), wire["images"][0]["dataBase64"])
                self.api("jobs/"+job["localId"]+"/cancel", {})
                saved = server.Store(self.home, transport=self.gateway).find(job["localId"])
                self.assertEqual(instructions, saved["retry"]["instructions"])
                retry = self.api("jobs/"+job["localId"]+"/retry", {})
                self.assertEqual(instructions, retry["retry"]["instructions"])
                self.assertEqual(wire, self.gateway.calls[-1][3])

    def test_codex_instructions_optional_and_validated(self):
        self.configure()
        base = {"mode":"text", "model":"model-id", "prompt":"story"}
        for extra in ({}, {"instructions":""}, {"instructions":"  \n\t "}):
            job = self.api("codex/submit", {**base, **extra})
            self.assertNotIn("instructions", self.gateway.calls[-1][3])
            self.assertNotIn("instructions", job["retry"])
        limit = "镜"*20000
        job = self.api("codex/submit", {**base, "instructions":"  "+limit+"  "})
        self.assertEqual(limit, job["retry"]["instructions"])
        self.assertEqual(limit, self.gateway.calls[-1][3]["instructions"])
        count = len(self.gateway.calls)
        for value in (None, False, 123, [], {}, limit+"镜"):
            with self.subTest(value=type(value).__name__):
                error = self.api("codex/submit", {**base, "instructions":value}, status=400)
                self.assertIn("系统提示词", error["error"])
        self.assertEqual(count, len(self.gateway.calls))

    def test_workflow_system_prompts_are_redacted_in_history_and_llm_retry(self):
        self.configure()
        system = "专业导演提示词"
        draft = {"tab":"script", "text":{"engine":"llm", "system":system, "twoStage":True}}
        job = self.api("media/submit", {"kind":"llm",
            "job":{"profile":"local-model", "prompt":"故事", "max_tokens":8192, "system_prompt":system},
            "workflowDraft":draft, "draftFiles":{"cast0":{"mime":"image/png","data":b64(PNG)}}})
        wire = self.gateway.calls[-1][3]
        self.assertEqual(system, wire["job"]["system_prompt"])
        self.assertNotIn("files", wire)
        self.assertNotIn("draftFiles", wire)
        self.api("jobs/"+job["localId"]+"/cancel", {})
        retry = self.api("jobs/"+job["localId"]+"/retry", {})
        self.assertEqual(wire, self.gateway.calls[-1][3])
        self.assertEqual(draft, retry["retry"]["workflowDraft"])
        # Configured credentials echoed in free-form instructions must not persist.
        private = "codex-fixture-private"
        codex = self.codex("text", instructions="规则 "+private,
                           workflowDraft={"text":{"system":private}})
        self.assertNotIn(private, json.dumps(codex))
        self.assertNotIn(private, (self.home/"jobs.json").read_text(encoding="utf-8"))
        self.assertNotIn(private, json.dumps(self.api("state")))

    def test_workflow_draft_local_references_and_exact_retry(self):
        self.configure()
        draft = {"tab":"script", "premise":"A story", "text":{"engine":"llm", "model":"local-model", "token":"discard"},
                 "cast":[{"id":"custom", "name":"Cat", "draftSlot":"cast0"}],
                 "nested":{"api_key":"not-stored", "value":"llm-fixture-private"}}
        files = {"cast0":{"mime":"image/png","data":b64(PNG)}}
        for kind in ("llm", "codex"):
            if kind == "llm":
                job = self.api("media/submit", {"kind":"llm","job":{"profile":"local-model","prompt":"script"},
                    "engineTag":"workflow","taskLabel":"剧本生成","workflowDraft":draft,"draftFiles":files})
            else:
                job = self.api("codex/submit", {"mode":"text","model":"model-id","prompt":"script",
                    "engineTag":"workflow","taskLabel":"剧本生成","workflowDraft":draft,"draftFiles":files})
            self.assertEqual([], job["references"])
            self.assertEqual(job["workflowDraft"], job["retry"]["workflowDraft"])
            self.assertNotIn("token", job["workflowDraft"]["text"])
            self.assertNotIn("api_key", job["workflowDraft"]["nested"])
            self.assertNotIn("llm-fixture-private", json.dumps(job))
            ref = job["draftReferences"][0]
            self.assertTrue(ref["available"])
            self.assertEqual("cast0", ref["slot"])
            self.assertEqual(PNG, (self.home/"references"/ref["filename"]).read_bytes())
            self.assertEqual(PNG, self.request(ref["url"])[2])
            self.assertNotIn("workflowDraft", self.gateway.calls[-1][3])
            self.assertNotIn("draftFiles", self.gateway.calls[-1][3])
            self.assertNotIn(b64(PNG), json.dumps(self.gateway.calls[-1][3]))
            saved = json.loads((self.home/"jobs.json").read_text(encoding="utf-8"))
            self.assertEqual(job["workflowDraft"], saved[0]["workflowDraft"])
            self.api("jobs/"+job["localId"]+"/cancel", {})
            retry = self.api("jobs/"+job["localId"]+"/retry", {})
            self.assertEqual(job["workflowDraft"], retry["workflowDraft"])
            self.assertEqual([], retry["references"])
            self.assertTrue(retry["draftReferences"][0]["available"])
            self.assertNotEqual(ref["filename"], retry["draftReferences"][0]["filename"])
            self.assertNotIn(b64(PNG), json.dumps(self.gateway.calls[-1][3]))
            self.api("jobs/"+job["localId"], {}, method="DELETE")
            self.assertFalse((self.home/"references"/ref["filename"]).exists())
            # Missing optional draft images must not disable exact retry.
            self.api("jobs/"+retry["localId"]+"/cancel", {})
            (self.home/"references"/retry["draftReferences"][0]["filename"]).unlink()
            with self.server.store.lock:
                public = self.server.store.public_job(self.server.store.find(retry["localId"]))
            self.assertFalse(public["draftReferences"][0]["available"])
            self.assertTrue(public["canRetry"])
        self.api("jobs/clear", {})
        self.assertFalse(list((self.home/"references").iterdir()))

    def test_invalid_draft_images_rejected_and_cleaned(self):
        self.configure()
        body = {"mode":"text","model":"model-id","prompt":"script","workflowDraft":{"tab":"script"}}
        for bad in ({"mime":"video/mp4","data":b64(VIDEO)}, {"mime":"image/png","data":"invalid!"},
                    {"mime":"image/png","data":b64(VIDEO)}, {"mime":"image/png","data":""}):
            self.api("codex/submit", {**body, "draftFiles":{"cast0":{"mime":"image/png","data":b64(PNG)}, "cast1":bad}}, status=400 if bad["data"] else 413)
            self.assertFalse(list((self.home/"references").iterdir()))
        self.api("codex/submit", {**body,"workflowDraft":[]}, status=400)

    def test_background_transfer_progress_and_retry(self):
        self.configure()
        upload_started, upload_release = threading.Event(), threading.Event()
        download_started, download_release = threading.Event(), threading.Event()
        def gated(url, method, token, body=None, **kwargs):
            if kwargs.get("on_upload"):
                total = len(server.pack_json(body))
                kwargs["on_upload"](total//2, total)
                upload_started.set()
                if not upload_release.wait(5):
                    raise server.Error("上传超时", 502)
            if kwargs.get("on_download"):
                kwargs["on_download"](len(VIDEO)//2, len(VIDEO))
                download_started.set()
                if not download_release.wait(5):
                    raise server.Error("下载超时", 502)
            return self.gateway(url, method, token, body, **kwargs)
        self.server.store.transport = gated
        body = {"kind":"studio","job":{"task":"video.studio","mode":"swap","consent":True},
                "files":{"video":{"mime":"video/mp4","data":b64(VIDEO)}, "ref0":{"mime":"image/png","data":b64(PNG)}}}
        try:
            job = self.api("media/submit", body, settle=False)
            self.assertEqual(("uploading",0), (job["status"], job["transferBytes"]))
            self.assertTrue(upload_started.wait(2))
            path = "jobs/"+job["localId"]
            live = self.api(path+"/poll", {}, settle=False)
            self.assertEqual("uploading", live["status"])
            self.assertEqual(live["transferTotal"]//2, live["transferBytes"])
            self.assertTrue(all((self.home/"references"/r["filename"]).is_file() for r in live["references"]))
            self.assertIn("retry", json.loads((self.home/"jobs.json").read_text(encoding="utf-8"))[0])
            upload_release.set()
            job = self.settle(job)
            self.assertEqual(("queued",0,0),(job["status"],job["transferBytes"],job["transferTotal"]))
            self.gateway.complete(job, "video/mp4", VIDEO)
            downloading = self.api(path+"/poll", {}, settle=False)
            self.assertEqual(("downloading",0,len(VIDEO)),(downloading["status"],downloading["transferBytes"],downloading["transferTotal"]))
            self.assertTrue(download_started.wait(2))
            count = len(self.gateway.calls)
            live = self.api(path+"/poll", {}, settle=False)
            self.assertEqual(("downloading",len(VIDEO)//2,len(VIDEO)),(live["status"],live["transferBytes"],live["transferTotal"]))
            self.assertEqual(count, len(self.gateway.calls))
            download_release.set()
            done = self.settle(downloading)
            self.assertEqual("completed",done["status"])
            self.assertEqual(VIDEO,self.request(done["artifacts"][0]["url"])[2])
        finally:
            upload_release.set(); download_release.set()

    def test_download_auto_retry_and_redownload_without_submission(self):
        self.configure()
        for legacy in (False, True):
            with self.subTest(legacy=legacy), patch.object(server, "DOWNLOAD_RETRY_DELAY", 0):
                job = self.api("media/submit", {"kind":"media",
                    "job":{"capability":"text_to_video","profile":"h3","prompt":"fixture",
                           "width":832,"height":480,"frames":73},"files":{}})
                self.gateway.complete(job, "video/mp4", VIDEO)
                calls = []
                def interrupted(url, method, token, body=None, **kwargs):
                    if kwargs.get("destination"):
                        part = kwargs["destination"]
                        self.assertTrue(kwargs["resume"])
                        calls.append(part.stat().st_size if part.exists() else 0)
                        kwargs["destination"].write_bytes(VIDEO[:3])
                        kwargs["on_download"](3, len(VIDEO))
                        if len(calls) == 1:
                            raise OSError("connection dropped")
                        return 3
                    return self.gateway(url, method, token, body, **kwargs)
                self.server.store.transport = interrupted
                path = "jobs/"+job["localId"]
                initial = self.api(path+"/poll", {}, settle=False)
                self.assertEqual("downloading", initial["status"])
                failed = self.settle(initial)
                self.assertEqual([0, 3, 3, 3, 3, 3], calls)
                part = self.home/"artifacts"/f'.resume-{job["localId"]}-0.part'
                self.assertEqual(VIDEO[:3], part.read_bytes())
                self.assertTrue(failed["canRedownload"])
                self.assertEqual("下载失败", failed["stage"])
                self.assertTrue(failed["downloadFailed"])
                self.assertEqual([dict(index=0,mime="video/mp4",url=job["statusUrl"]+"/artifacts/0",
                                       size=len(VIDEO),limit=server.MAX_ARTIFACT)], failed["pendingDownloads"])
                if legacy:
                    with self.server.store.lock:
                        old = self.server.store.find(job["localId"])
                        old.pop("pendingDownloads")
                        old.pop("downloadFailed")
                        self.server.store.save("jobs", self.server.store.jobs)
                self.gateway.calls.clear()
                attempts = []
                def flaky(url, method, token, body=None, **kwargs):
                    if kwargs.get("destination"):
                        attempts.append(kwargs["destination"].stat().st_size)
                        if len(attempts) == 1:
                            raise server.Error("服务连接异常", 502)
                        with kwargs["destination"].open("ab") as stream:
                            stream.write(VIDEO[3:])
                        kwargs["on_download"](len(VIDEO), len(VIDEO))
                        return len(VIDEO)
                    return self.gateway(url, method, token, body, **kwargs)
                self.server.store.transport = flaky
                restarting = self.api(path+"/redownload", {}, settle=False)
                self.assertEqual(("downloading", job["localId"], 3, len(VIDEO)),
                                 (restarting["status"], restarting["localId"], restarting["transferBytes"], restarting["transferTotal"]))
                done = self.settle(restarting)
                self.assertEqual([3, 3], attempts)
                self.assertEqual("completed", done["status"])
                self.assertFalse(done["canRedownload"])
                self.assertNotIn("pendingDownloads", done)
                self.assertFalse(done.get("downloadFailed"))
                self.assertEqual(VIDEO, (self.home/"artifacts"/done["artifacts"][0]["filename"]).read_bytes())
                self.assertFalse(part.exists())
                self.assertEqual([job["statusUrl"]] if legacy else [],
                                 [c[0] for c in self.gateway.calls if c[0] == job["statusUrl"]])
                self.assertTrue(all(c[1] == "GET" for c in self.gateway.calls))
                self.server.store.transport = self.gateway

    def test_serial_download_queue_and_cancel_while_waiting(self):
        self.configure()
        jobs = []
        for _ in range(3):
            job = self.api("media/submit", {"kind":"media", "job":{"capability":"text_to_video",
                "profile":"h3","prompt":"fixture","width":832,"height":480,"frames":73},"files":{}})
            self.gateway.complete(job, "video/mp4", VIDEO)
            jobs.append(job)
        started, release = threading.Event(), threading.Event()
        calls = []
        def gated(url, method, credential, *args, **kwargs):
            if kwargs.get("destination"):
                calls.append(url)
                if url == jobs[0]["statusUrl"]+"/artifacts/0":
                    started.set()
                    if not release.wait(5):
                        raise RuntimeError("test download stalled")
            return self.gateway(url, method, credential, *args, **kwargs)
        self.server.store.transport = gated
        try:
            first = self.api("jobs/"+jobs[0]["localId"]+"/poll", {}, settle=False)
            self.assertTrue(started.wait(2))
            second = self.api("jobs/"+jobs[1]["localId"]+"/poll", {}, settle=False)
            third = self.api("jobs/"+jobs[2]["localId"]+"/poll", {}, settle=False)
            self.assertEqual(("downloading", "排队下载结果"), (second["status"], second["stage"]))
            self.assertEqual("排队下载结果", third["stage"])
            part = self.server.store.resume_path(jobs[2], 0)
            part.write_bytes(VIDEO[:3])
            self.assertEqual("cancelled", self.api("jobs/"+jobs[2]["localId"]+"/cancel", {})["status"])
            self.assertFalse(part.exists())
            self.assertEqual(1, len(calls))
        finally:
            release.set()
        self.assertEqual("completed", self.settle(first)["status"])
        self.assertEqual("completed", self.settle(second)["status"])
        self.assertEqual([j["statusUrl"]+"/artifacts/0" for j in jobs[:2]], calls)
        self.assertEqual([], list((self.home/"artifacts").glob(".resume-*.part")))

    def test_resume_cleanup_on_remove_and_expire(self):
        self.configure()
        store = self.server.store
        for operation in ("remove", "expire_download", "cancel"):
            job = self.api("media/submit", {"kind":"media", "job":{"capability":"text_to_video",
                "profile":"h3","prompt":"fixture","width":832,"height":480,"frames":73},"files":{}})
            with store.lock:
                live = store.find(job["localId"])
                live["status"] = "downloading"
                part = store.resume_path(live, 0)
                part.write_bytes(VIDEO[:3])
                getattr(store, operation)(live)
                self.assertFalse(part.exists())

    def test_download_expired_or_unauthorized_is_not_retried(self):
        self.configure()
        for status in (401, 403, 404, 410):
            with self.subTest(status=status):
                job = self.api("media/submit", {"kind":"media",
                    "job":{"capability":"text_to_video","profile":"h3","prompt":"fixture",
                           "width":832,"height":480,"frames":73},"files":{}})
                self.gateway.complete(job, "video/mp4", VIDEO)
                calls = []
                def rejected(url, method, token, body=None, **kwargs):
                    if kwargs.get("destination"):
                        calls.append(url)
                        # exchange() preserves upstream status separately from public 502.
                        raise server.Error("服务请求失败", 502, upstream_status=status)
                    return self.gateway(url, method, token, body, **kwargs)
                self.server.store.transport = rejected
                path = "jobs/"+job["localId"]
                failed = self.api(path+"/poll", {})
                self.assertEqual(1, len(calls))
                expired = status in (404, 410)
                self.assertEqual(not expired, failed["canRedownload"])
                if expired:
                    self.assertTrue(failed["downloadExpired"])
                    self.assertFalse(failed["downloadFailed"])
                    self.assertEqual(server.DOWNLOAD_EXPIRED, failed["errorMessage"])
                    self.api(path+"/redownload", {}, status=409)
                with self.server.store.lock:
                    old = self.server.store.find(job["localId"])
                    old.update(stage="下载失败", status="failed")
                    for key in ("pendingDownloads", "downloadExpired", "downloadFailed"):
                        old.pop(key, None)
                def gone(url, method, token, body=None, **kwargs):
                    self.assertEqual((job["statusUrl"], "GET"), (url, method))
                    raise server.Error("服务请求失败", 502, upstream_status=410 if status % 2 else 404)
                self.server.store.transport = gone
                reply = self.api(path+"/redownload", {}, status=410)
                self.assertEqual(server.DOWNLOAD_EXPIRED, reply["error"])
                saved = self.server.store.public_job(self.server.store.find(job["localId"]))
                self.assertFalse(saved["canRedownload"])
                self.assertTrue(saved["downloadExpired"])
                self.assertEqual(server.DOWNLOAD_EXPIRED, saved["errorMessage"])
                self.server.store.transport = self.gateway

    def test_upload_failure_and_cancel_preserve_retry(self):
        self.configure()
        started, release = threading.Event(), threading.Event()
        def fail(url, method, token, body=None, **kwargs):
            kwargs["on_upload"](1, len(server.pack_json(body)))
            started.set()
            release.wait(5)
            raise server.Error("网络中断", 502)
        self.server.store.transport = fail
        try:
            job = self.api("codex/submit", {"mode":"text","prompt":"test","model":"model-id"}, settle=False)
            self.assertTrue(started.wait(2))
            cancelled = self.api("jobs/"+job["localId"]+"/cancel", {})
            self.assertEqual("cancelled",cancelled["status"])
            self.assertTrue(cancelled["canRetry"])
            release.set()
            failed = self.api("jobs/"+job["localId"]+"/retry", {})
            self.assertEqual("failed",failed["status"])
            self.assertTrue(failed["canRetry"])
            self.server.store.transport = self.gateway
            self.assertEqual("queued",self.api("jobs/"+failed["localId"]+"/retry", {})["status"])
        finally:
            release.set()

    def test_studio_error_codes(self):
        self.configure()
        for code, message in server.STUDIO_ERRORS.items():
            job = self.codex("text")
            self.gateway.jobs[job["statusUrl"]] = {"status":"failed","result":{"code":code}}
            self.assertEqual(server.with_error_code(message, code),self.api("jobs/"+job["localId"]+"/poll", {})["errorMessage"])

    def test_actionable_failed_jobs_and_unknown_codes(self):
        self.configure()
        examples = {
            "EMPTY": "max_tokens", "BUSY": "GPU 算力", "OOM": "显存",
            "STARTUP_TIMEOUT": "首次冷启动", "WORKER_ERROR": "切换其他模型",
            "SEGMENT_FAILED": "减少单次镜头数", "FUTURE_GATEWAY_FAILURE": "检查素材",
        }
        for code, hint in examples.items():
            with self.subTest(code=code):
                job = self.api("media/submit", {"kind":"llm", "job":{
                    "profile":"local-model", "prompt":"test", "max_tokens":1024}})
                self.gateway.jobs[job["statusUrl"]] = {"status":"failed", "error":{"code":code},
                    "result":{"text":"Traceback: /private/log.py", "errorMessage":"private raw response"}}
                failed = self.api("jobs/"+job["localId"]+"/poll", {})
                self.assertEqual(code, failed["result"]["errorCode"])
                self.assertIn(hint, failed["errorMessage"])
                self.assertIn(f"（错误码：{code}）", failed["errorMessage"])
                self.assertEqual(failed["errorMessage"], self.api("state")["jobs"][0]["errorMessage"])
                self.assertNotRegex(json.dumps(failed, ensure_ascii=False), r"Traceback|private raw response")
        for code in ("https://private.test", "A"*65, "L"+"20_BAD"):
            job = self.codex()
            self.gateway.jobs[job["statusUrl"]] = {"status":"failed", "result":{"errorCode":code}}
            failed = self.api("jobs/"+job["localId"]+"/poll", {})
            self.assertNotIn("errorCode", failed["result"])
            self.assertNotIn(code, failed["errorMessage"])

    def test_submit_poll_http_errors_preserve_code_and_retry_state(self):
        self.configure()
        job = self.codex()
        def fail(status, code):
            def transport(*args, **kwargs):
                raise server.Error(server.http_error_message(status, code), 502, code, upstream_status=status)
            return transport
        self.server.store.transport = fail(504, "FUTURE_TIMEOUT")
        try:
            response = self.api("jobs/"+job["localId"]+"/poll", {}, status=502)
            self.assertIn("FUTURE_TIMEOUT", response["error"])
            self.assertIn("HTTP 504", response["error"])
            self.assertEqual("queued", self.server.store.find(job["localId"])["status"])
            self.server.store.transport = fail(429, "BUSY")
            failed = self.codex()
            self.assertEqual("failed", failed["status"])
            self.assertEqual("BUSY", failed["result"]["errorCode"])
            self.assertIn("HTTP 429", failed["errorMessage"])
            self.assertIn("GPU", failed["errorMessage"])
        finally:
            self.server.store.transport = self.gateway

    def test_codex_poll_exact_error_code_and_safe_upstream_detail(self):
        self.configure()
        explanation = "抱歉，本次图片生成请求被系统拦截，未能生成角色参考图。"
        for result, extra in (
            ({"error":{"code":"DIRECT_EMPTY_IMAGE", "details":{"text":explanation + " codex-fixture-private\nTraceback: /private/secret.py"}}}, {}),
            ({"errorCode":"DIRECT_EMPTY_IMAGE", "details":{"text":explanation + " Authorization: Bearer another-private-token"}}, {}),
            ({"code":"DIRECT_EMPTY_IMAGE", "details":{"text":explanation + " C:\\private\\stack.java"}}, {}),
            ({"details":{"text":explanation + "\nFile \"debug.py\", line 10"}}, {"errorCode":"DIRECT_EMPTY_IMAGE"}),
        ):
            job = self.codex()
            self.gateway.jobs[job["statusUrl"]] = {"status":"failed", "result":result, **extra}
            failed = self.api("jobs/"+job["localId"]+"/poll", {})
            self.assertEqual("DIRECT_EMPTY_IMAGE", failed["result"]["errorCode"])
            self.assertTrue(failed["result"]["errorDetail"].startswith(explanation))
            self.assertIn(server.ERROR_CATALOG["DIRECT_EMPTY_IMAGE"], failed["errorMessage"])
            self.assertIn(explanation, failed["errorMessage"])
            self.assertEqual(failed["errorMessage"], failed["result"]["errorMessage"])
            self.assertNotRegex(json.dumps(failed, ensure_ascii=False), r"fixture-private|another-private-token|Traceback|private[\\/]|debug\.py")
        self.assertEqual(300, len(server.safe_error_detail("说明" * 200)))
        self.assertEqual("", server.safe_error_detail({"text":"not a string"}))
        self.assertEqual("", server.safe_error_detail("Traceback: /private/path"))

    def test_retry_all_engines_uses_current_credentials_and_saved_slots(self):
        self.configure()
        files = {"video": {"mime":"video/mp4", "data":b64(VIDEO)},
                 "ref0": {"mime":"image/png", "data":b64(PNG)},
                 "audio_source": {"mime":"audio/wav", "data":b64(AUDIO)}}
        jobs = [
            self.codex("vision", engineTag="workflow", taskLabel="workflow step"),
            self.api("media/submit", {"kind":"media", "job":{"capability":"reference_video","profile":"h3"}, "files":files}),
            self.api("media/submit", {"kind":"studio", "job":{"task":"video.studio","mode":"refine","consent":True}, "files":files}),
            self.api("media/submit", {"kind":"llm", "job":{"profile":"local-model","prompt":"hello","max_tokens":512,
                      "system_prompt":"system","enable_thinking":True,"authorization":"llm-fixture-private"}}),
            self.api("media/extract", {"text":"https://v.douyin.com/example/"})
        ]
        for j in jobs:
            self.assertFalse(j["canRetry"])
            self.api("jobs/"+j["localId"]+"/retry", {}, status=409)
            self.gateway.jobs[j["statusUrl"]] = {"status":"failed"}
            self.assertTrue(self.api("jobs/"+j["localId"]+"/poll", {})["canRetry"])
        self.api("settings/codex", {"codexToken":"codex-new-private"})
        self.api("settings/media", {"mediaToken":"media-new-private","studioToken":"studio-new-private"})
        self.api("settings/llm", {"llmToken":"llm-new-private"})
        for j in jobs:
            path = "jobs/"+j["localId"]+"/retry"
            studio = j["kind"] == "studio"
            if studio:
                self.assertNotIn("consent", j["retry"]["job"])
                for invalid in ({}, {"consentConfirmed":False}, {"consentConfirmed":"true"}):
                    count = len(self.gateway.calls)
                    self.api(path, invalid, status=409)
                    self.assertEqual(count, len(self.gateway.calls))
            new = self.api(path, {"consentConfirmed":True} if studio else {})
            self.assertNotEqual(j["localId"], new["localId"])
            self.assertEqual("queued", new["status"])
            self.assertFalse(new["canRetry"])
            _, _, token, wire, _ = self.gateway.calls[-1]
            self.assertEqual(j["credential"]+"-new-private", token)
            if j["kind"] in {"media","studio"}:
                self.assertEqual(files, wire["files"])
                self.assertEqual(3, len(new["references"]))
                for ref in new["references"]:
                    self.assertTrue((self.home/"references"/ref["filename"]).is_file())
                if studio: self.assertIs(wire["job"]["consent"], True)
            elif j["kind"] == "codex":
                self.assertEqual(b64(PNG), wire["images"][0]["dataBase64"])
                self.assertEqual("workflow", new["engineTag"])
                self.assertEqual("workflow step", new["taskLabel"])
            elif j["kind"] == "llm":
                self.assertEqual("system", wire["job"]["system_prompt"])
                self.assertNotIn("authorization", wire["job"])
            else:
                self.assertEqual(j["retry"]["text"], wire["text"])
        saved = self.api("state")["jobs"]
        self.assertEqual(10, len(saved))
        self.assertTrue(all(next(x for x in saved if x["localId"] == j["localId"])["status"] == "failed" for j in jobs))
        raw = (self.home/"jobs.json").read_text(encoding="utf-8")
        for slot in ["codex","media","studio","llm"]:
            self.assertNotIn(slot+"-fixture-private", raw)
            self.assertNotIn(slot+"-new-private", raw)
        self.assertNotIn('"consent":', raw)
        self.assertNotIn('"authorization":', raw)

    def test_retry_cancelled_legacy_missing_references_and_cleanup(self):
        self.configure()
        job = self.codex()
        path = "jobs/"+job["localId"]
        self.assertTrue(self.api(path+"/cancel", {})["canRetry"])
        self.assertEqual("queued", self.api(path+"/retry", {})["status"])
        ref = self.home/"references"/job["references"][0]["filename"]
        ref.unlink()
        self.assertFalse(next(j for j in self.api("state")["jobs"] if j["localId"] == job["localId"])["canRetry"])
        self.api(path+"/retry", {}, status=409)
        self.server.store.find(job["localId"]).pop("retry")
        self.api(path+"/retry", {}, status=409)
        self.api("jobs/clear", {})
        self.assertEqual([], list((self.home/"references").iterdir()))

    def test_legacy_retry_recovers_saved_inputs_for_all_engines(self):
        self.configure()
        video = {"mime":"video/mp4", "data":b64(VIDEO)}
        image = {"mime":"image/png", "data":b64(PNG)}
        swap_files = {"video":video, "ref0":image, "ref1":image}
        cases = [
            (self.api("media/submit", {"kind":"studio", "taskLabel":"视频换脸",
                "job":{"task":"video.studio","mode":"swap","consent":True}, "files":swap_files}), swap_files),
            (self.api("media/submit", {"kind":"studio", "taskLabel":"视频换脸",
                "job":{"task":"video.studio","mode":"upscale","upscale":True,"consent":True}, "files":{"video":video}}), {"video":video}),
            (self.codex("image"), None), (self.codex("vision"), None),
            (self.api("media/submit", {"kind":"media", "taskLabel":"图生图",
                "job":{"capability":"image_to_image","profile":"flux","prompt":"hello"}, "files":{"image":image}}), {"image":image}),
            (self.api("media/submit", {"kind":"media", "taskLabel":"多图生视频",
                "job":{"capability":"reference_video","profile":"h3","prompt":"hello"}, "files":{"ref0":image,"ref1":image}}), {"ref0":image,"ref1":image}),
            (self.api("media/submit", {"kind":"llm", "job":{"profile":"local-model","prompt":"hello"}}), None),
            (self.api("media/extract", {"text":"https://v.douyin.com/example/"}), None),
        ]
        store = self.server.store
        for j, files in cases:
            with self.subTest(kind=j["kind"], label=j["taskLabel"], files=list(files or {})):
                old = store.find(j["localId"])
                del old["retry"]
                self.gateway.jobs[j["statusUrl"]] = {"status":"failed"}
                path = "jobs/"+j["localId"]
                self.assertTrue(self.api(path+"/poll", {})["canRetry"])
                self.assertNotIn("retry", old)
                if j["kind"] == "studio":
                    calls = len(self.gateway.calls)
                    self.api(path+"/retry", {}, status=409)
                    self.assertEqual(calls, len(self.gateway.calls))
                new = self.api(path+"/retry", {"consentConfirmed":True} if j["kind"] == "studio" else {})
                self.assertEqual("queued", new["status"])
                self.assertIn("retry", new)
                url, _, _, wire, _ = self.gateway.calls[-1]
                if files is not None:
                    self.assertEqual(files, wire["files"])
                    if j["kind"] == "studio":
                        self.assertEqual("swap" if "ref0" in files else "upscale", wire["job"]["mode"])
                        self.assertEqual(("v4","1a"), (wire["job"]["algorithm"],wire["job"]["variant"]))
                        self.assertIs(wire["job"]["consent"], True)
                        self.assertEqual("ref0" not in files, wire["job"]["upscale"])
                elif j["kind"] == "codex":
                    self.assertEqual("image" if j["taskLabel"] == "生图" else "text", url.rsplit("/",1)[-1])
                    self.assertEqual(b64(PNG), wire["images"][0]["dataBase64"])
                elif j["kind"] == "llm":
                    self.assertEqual({"profile":"local-model","prompt":"hello","max_tokens":1024}, wire["job"])
                else:
                    self.assertEqual(j["prompt"], wire["text"])
                self.assertTrue(all(r["available"] for r in new["references"]))

    def test_legacy_retry_rejects_missing_required_or_invalid_slots_but_reports_survivors(self):
        self.configure()
        job = self.api("media/submit", {"kind":"studio", "taskLabel":"视频换脸",
            "job":{"task":"video.studio","mode":"swap","consent":True},
            "files":{"video":{"mime":"video/mp4","data":b64(VIDEO)},
                     "ref0":{"mime":"image/png","data":b64(PNG)}}})
        old = self.server.store.find(job["localId"])
        del old["retry"]
        old["status"] = "cancelled"
        ref = old["references"][1]
        ref["name"] = "ref2"
        self.assertFalse(self.server.store.can_retry(old))
        ref["name"] = "ref0"
        self.assertTrue(self.server.store.can_retry(old))
        (self.home/"references"/ref["filename"]).unlink()
        public = next(j for j in self.api("state")["jobs"] if j["localId"]==job["localId"])
        self.assertFalse(public["canRetry"])
        self.assertEqual([True, False], [r["available"] for r in public["references"]])
        self.api("jobs/"+job["localId"]+"/retry", {"consentConfirmed":True}, status=409)
        media = self.api("media/submit", {"kind":"media", "taskLabel":"图生图",
            "job":{"capability":"image_to_image","profile":"flux","prompt":"hello"}})
        old = self.server.store.find(media["localId"])
        del old["retry"]
        old["status"] = "failed"
        self.assertFalse(self.server.store.can_retry(old))

    def test_local_host_origin_and_content_type(self):
        self.api("state", headers={"Host":"evil.example"}, status=403)
        self.api("state", headers={"Origin":"https://evil.example"}, status=403)
        self.api("state", headers={"Origin":"null"}, status=403)
        self.api("state", headers={"Origin":"http://127.0.0.1:1"}, status=403)
        self.api("state", headers={"Sec-Fetch-Site":"cross-site"}, status=403)
        self.api("state", headers={"Origin":f"http://127.0.0.1:{self.port}"})
        self.api("state", headers={"Host":f"localhost:{self.port}","Origin":f"http://localhost:{self.port}"})
        self.api("jobs/clear", {}, headers={"Content-Type":"text/plain"}, status=415)
        self.assertEqual([], self.gateway.calls)

    def test_masking_settings_and_catalog_refresh(self):
        state = self.configure()
        for key in ("Codex","Media","Studio","Llm"):
            self.assertTrue(state["config"]["has"+key+"Token"])
        self.assertNotIn("fixture-private", json.dumps(state))
        self.assertNotIn("codexToken", state["config"])
        self.assertEqual("model-id", state["codexCatalog"]["models"][0]["id"])
        self.assertTrue(state["llmCatalog"]["models"][0]["ready"])
        self.api("codex/refresh", {"force":True})
        self.assertTrue(self.gateway.calls[-1][0].endswith("/v1/models?refresh=true"))
        self.api("settings/codex", {"codexToken":None})
        self.assertTrue(self.api("state")["config"]["hasCodexToken"])
        self.api("settings/codex", {"codexBase":"https://different.example"}, status=400)
        self.api("settings/codex", {"codexBase":"http://localhost","codexToken":"key"}, status=400)
        self.api("settings/codex", {"codexToken":""})
        self.assertFalse(self.api("state")["config"]["hasCodexToken"])
        if os.name == "posix":
            self.assertEqual(0o600, (self.home/"config.json").stat().st_mode & 0o777)

    def test_media_catalog_refresh_does_not_block_state_and_preserves_cache_on_failure(self):
        self.configure()
        cached = self.api("state")["mediaCatalog"]
        entered, release, state_done = threading.Event(), threading.Event(), threading.Event()
        refresh_result, state_result = [], []
        store = self.server.store
        def slow_transport(url, method, token, *args, **kwargs):
            if url.endswith("/v1/catalog"):
                entered.set()
                if not release.wait(5):
                    raise server.Error("fixture timeout", 502)
                raise server.Error("fixture offline", 502)
            return self.gateway(url, method, token, *args, **kwargs)
        store.transport = slow_transport
        def refresh():
            refresh_result.append(self.request("/api/media/refresh", {})[0])
        def state():
            try:
                state_result.append(self.api("state")["mediaCatalog"])
            finally:
                state_done.set()
        refresher = threading.Thread(target=refresh, daemon=True)
        reader = threading.Thread(target=state, daemon=True)
        refresher.start()
        try:
            self.assertTrue(entered.wait(2))
            reader.start()
            self.assertTrue(state_done.wait(2), "state request blocked by catalog network I/O")
            self.assertEqual([cached], state_result)
        finally:
            release.set()
            refresher.join(6)
            if reader.ident is not None:
                reader.join(6)
            store.transport = self.gateway
        self.assertEqual([502], refresh_result)
        self.assertEqual(cached, self.api("state")["mediaCatalog"])
        self.assertEqual(cached, json.loads((self.home/"catalogs.json").read_text(encoding="utf-8"))["mediaCatalog"])

    def test_media_catalog_request_uses_bounded_timeout(self):
        with patch("server.urllib.request.build_opener") as opener:
            opener.return_value.open.side_effect = urllib.error.URLError("fixture offline")
            with self.assertRaises(server.Error):
                server.exchange("https://fixture.example/v1/catalog", "GET", "fixture-token")
            self.assertLessEqual(opener.return_value.open.call_args.kwargs["timeout"], 15)

    def test_later_catalog_refresh_cannot_be_overwritten_by_slow_startup(self):
        self.configure()
        store = self.server.store
        entered, release = threading.Event(), threading.Event()
        first_result = []
        fresh = {"version":"new", "tasks":{}, "routes":{}}
        stale = {"version":"old", "tasks":{}, "routes":{}}
        def transport(url, method, token, *args, **kwargs):
            if url.endswith("/v1/catalog"):
                if not entered.is_set():
                    entered.set()
                    release.wait(5)
                    return stale
                return fresh
            return self.gateway(url, method, token, *args, **kwargs)
        store.transport = transport
        thread = threading.Thread(target=lambda: first_result.append(self.request("/api/media/refresh", {})[0]), daemon=True)
        thread.start()
        try:
            self.assertTrue(entered.wait(2))
            self.assertEqual(fresh, self.api("media/refresh", {}))
        finally:
            release.set()
            thread.join(6)
            store.transport = self.gateway
        self.assertEqual([409], first_result)
        self.assertEqual(fresh, self.api("state")["mediaCatalog"])

    def test_full_prompt_persistence_and_legacy_preview(self):
        self.configure()
        prompt = "# Input\n" + r"\(a \star b = a + b + ab\)" + "x" * 20500
        job = self.codex(mode="text", prompt=prompt)
        self.assertEqual(prompt[:600], job["promptPreview"])
        self.assertEqual(prompt[:20000], job["prompt"])
        nested = self.api("media/submit", {"kind":"llm", "job":{
            "profile":"local-model", "prompt":"hello" * 200},
            "promptPreview":"short description"})
        self.assertEqual("hello" * 200, nested["prompt"])
        self.assertEqual("short description", nested["promptPreview"])
        saved = json.loads((self.home/"jobs.json").read_text(encoding="utf-8"))
        self.assertEqual(prompt[:20000], saved[1]["prompt"])
        legacy = dict(job, localId="legacy", promptPreview="legacy preview")
        del legacy["prompt"]
        saved.append(legacy)
        (self.home/"jobs.json").write_text(json.dumps(saved), encoding="utf-8")
        restarted = server.Store(self.home, transport=self.gateway)
        jobs = restarted.state()["jobs"]
        self.assertEqual(prompt[:20000], jobs[1]["prompt"])
        self.assertEqual("legacy preview", jobs[2]["promptPreview"])
        self.assertNotIn("prompt", jobs[2])

    def test_codex_image_poll_and_range_and_chain(self):
        self.configure()
        job = self.codex()
        url, method, token, payload, expected = self.gateway.calls[-1]
        self.assertTrue(url.endswith("/v1/image"))
        self.assertEqual(("POST","codex-fixture-private",202), (method,token,expected))
        self.assertEqual({"backend":"direct","prompt":"画一个棱镜","model":"model-id","reasoning":"high",
                          "count":1,"size":"1024x1536","quality":"high",
                          "images":[{"name":"ref.png","mimeType":"image/png","dataBase64":b64(PNG)}]}, payload)
        self.assertTrue((self.home/"references"/job["references"][0]["filename"]).exists())
        key = "jobs/"+job["localId"]+"/poll"
        self.assertEqual("running", self.api(key,{})["status"])
        self.gateway.complete(job,"image/png",PNG,effectiveModel="model-id")
        done = self.api(key,{})
        self.assertEqual("completed",done["status"])
        a = done["artifacts"][0]
        self.assertEqual(PNG,(self.home/"artifacts"/a["filename"]).read_bytes())
        status, headers, raw = self.request(a["url"],headers={"Range":"bytes=2-7"})
        self.assertEqual((206,PNG[2:8]),(status,raw))
        self.assertEqual("bytes 2-7/"+str(len(PNG)),headers["Content-Range"])
        self.assertEqual("no-store",headers["Cache-Control"])
        self.assertEqual(PNG[-4:],self.request(a["url"],headers={"Range":"bytes=-4"})[2])
        self.assertEqual(416,self.request(a["url"],headers={"Range":"bytes=999-"})[0])
        self.assertEqual(200,self.request(a["url"],method="HEAD")[0])
        self.assertEqual(404,self.request("/media/artifacts/..")[0])
        chain = self.api("jobs/"+job["localId"]+"/upscale-chain",{"mode":"fast"})
        self.assertEqual("media",chain["kind"])
        self.assertEqual({"capability":"image_upscale","profile":"fast"},self.gateway.calls[-1][3]["job"])
        self.api("jobs/"+job["localId"],{},method="DELETE")
        self.assertFalse((self.home/"artifacts"/a["filename"]).exists())
        self.assertFalse((self.home/"references"/job["references"][0]["filename"]).exists())

    def test_codex_vision_text_and_redaction(self):
        self.configure()
        job = self.codex("vision")
        self.assertTrue(self.gateway.calls[-1][0].endswith("/v1/text"))
        self.assertNotIn("count",self.gateway.calls[-1][3])
        self.gateway.complete(job,text="文字 codex-fixture-private")
        reply=self.api("jobs/"+job["localId"]+"/poll",{})
        self.assertNotIn("codex-fixture-private",json.dumps(reply))
        self.assertIn("文字",reply["result"]["text"])

    def test_media_studio_and_llm(self):
        self.configure()
        job=self.api("media/submit",{"kind":"media","job":{"capability":"image_to_video","profile":"h3","prompt":"动起来","frames":73},
            "files":{"image":{"mime":"image/png","data":b64(PNG)}},"upscale":{"enabled":True,"mode":"restore"}})
        self.assertEqual("media-fixture-private",self.gateway.calls[-1][2])
        self.assertEqual({"enabled":True,"mode":"restore"},self.gateway.calls[-1][3]["upscale"])
        self.gateway.complete(job,"video/mp4",VIDEO,upscaled=True,upscaleModel="SPAN")
        done=self.api("jobs/"+job["localId"]+"/poll",{})
        self.assertEqual(VIDEO,self.request(done["artifacts"][0]["url"])[2])
        studio={"kind":"studio","job":{"task":"video.studio","mode":"swap","algorithm":"v4","variant":"1a","consent":False,"upscale":True},
                "files":{"video":{"mime":"video/mp4","data":b64(VIDEO)},"ref0":{"mime":"image/png","data":b64(PNG)}}}
        self.api("media/submit",studio,status=400)
        studio["job"]["consent"]=True
        j=self.api("media/submit",studio)
        self.assertEqual("studio-fixture-private",self.gateway.calls[-1][2])
        self.assertEqual("v4",self.gateway.calls[-1][3]["job"]["algorithm"])
        self.api("jobs/"+j["localId"]+"/cancel",{})
        self.assertEqual("studio-fixture-private",self.gateway.calls[-1][2])
        payload={"kind":"llm","job":{"profile":"local-model","prompt":"写一个故事","max_tokens":2048,"enable_thinking":True,"system_prompt":"你好"}}
        j=self.api("media/submit",payload)
        self.assertEqual("llm-fixture-private",self.gateway.calls[-1][2])
        self.assertEqual(payload,self.gateway.calls[-1][3])
        self.gateway.complete(j,text="本地模型结果",gpus=list(range(8)))
        result=self.api("jobs/"+j["localId"]+"/poll",{})["result"]
        self.assertEqual("本地模型结果",result["text"])
        self.assertEqual(list(range(8)),result["gpus"])
        saved=next(x for x in self.api("state")["jobs"] if x["localId"]==j["localId"])
        self.assertEqual(list(range(8)),saved["result"]["gpus"])
        self.api("settings/llm",{"llmReuseMedia":True})
        self.api("media/submit",payload)
        self.assertEqual("media-fixture-private",self.gateway.calls[-1][2])

    def test_live_progress_forwarding_and_terminal_cleanup(self):
        self.configure()
        progress = dict(percent=48.1, phase="upscaling", label="2× SPAN 超清", current=640,
                        total=1331, unit="frames", secondsDone=26.7, secondsTotal=55.5,
                        step=5, steps=8, gpus=[1, 2, 3, 4, 5, 6, 7], queuePosition=2)
        for terminal in ("completed", "failed", "cancelled", "cancel_api"):
            with self.subTest(terminal=terminal):
                job = self.api("media/submit", dict(kind="media", job=dict(capability="video_upscale", profile="fast"),
                                                   files={"video":dict(mime="video/mp4", data=b64(VIDEO))}))
                route = "jobs/"+job["localId"]
                self.gateway.jobs[job["statusUrl"]] = dict(status="upscaling", progress=dict(progress, token="media-fixture-private", diagnostics={"raw": "ignored"}))
                running = self.api(route+"/poll", {})
                self.assertEqual(progress, running["progress"])
                self.assertEqual(progress, next(x for x in self.api("state")["jobs"] if x["localId"] == job["localId"])["progress"])
                self.gateway.jobs[job["statusUrl"]] = dict(status="running")
                self.assertNotIn("progress", self.api(route+"/poll", {}))
                self.gateway.jobs[job["statusUrl"]] = dict(status="running", progress=progress)
                self.assertEqual(progress, self.api(route+"/poll", {})["progress"])
                if terminal == "completed":
                    self.gateway.complete(job, "video/mp4", VIDEO)
                    self.gateway.jobs[job["statusUrl"]]["progress"] = progress
                elif terminal != "cancel_api":
                    self.gateway.jobs[job["statusUrl"]] = dict(status=terminal, progress=progress)
                done = self.api(route+("/cancel" if terminal == "cancel_api" else "/poll"), {})
                self.assertEqual("cancelled" if terminal == "cancel_api" else terminal, done["status"])
                self.assertNotIn("progress", done)
                self.assertNotIn("progress", next(x for x in json.loads((self.home/"jobs.json").read_text(encoding="utf-8")) if x["localId"] == job["localId"]))
        studio = self.api("media/submit", dict(kind="studio", job=dict(task="audio.clone", prompt="hi", consent=True),
                                               files={"audio":dict(mime="audio/wav", data=b64(AUDIO))}))
        self.gateway.jobs[studio["statusUrl"]] = dict(status="queued", progress=dict(queuePosition=2))
        self.assertEqual({"queuePosition": 2}, self.api("jobs/"+studio["localId"]+"/poll", {})["progress"])

    def test_progress_sanitization_is_strict_and_secret_safe(self):
        self.assertEqual({"percent": 0, "label":"准备 ••••", "gpus":[0, 2]},
                         server.sanitize_progress(dict(percent=0, current=True, total="8", secondsDone=float("nan"),
                             secondsTotal=float("inf"), step=-1, steps=10**1000, phase="https://fixture.example",
                             unit="<script>", label="准备 fixture-private", gpus=[0, 2, 2, "3", True, -1, 1.5, float("nan")],
                             credentials="secret", arbitrary={"nested":1}), "fixture-private"))
        self.assertEqual({"label":"准备"}, server.sanitize_progress({"label":"准备 Bearer private"}))
        for raw in (None, [], {}, {"percent":101}, {"percent":float("-inf")}, {"gpus":[None, "1"]}):
            self.assertIsNone(server.sanitize_progress(raw))

    def test_long_video_upscale_modes_and_gpu_metadata_round_trip(self):
        self.configure()
        shots = [dict(prompt="scene", frames=243), dict(prompt="second", frames=243, transition="continue")]
        for label in ("导演模式", "小朋友模式"):
            for mode in ("restore", "alternate", "fast"):
                job = self.api("media/submit", dict(kind="media", engineTag="workflow", taskLabel=label,
                    job=dict(capability="director", profile="h3md", shots=shots),
                    upscale=dict(enabled=True, mode=mode)))
                self.assertEqual(mode, self.gateway.calls[-1][3]["upscale"]["mode"])
                self.assertEqual(mode, job["retry"]["upscale"]["mode"])
        for mode in ("restore", "alternate", "fast"):
            job = self.api("media/submit", dict(kind="media", job=dict(capability="video_upscale", profile=mode),
                                               files={"video":dict(mime="video/mp4", data=b64(VIDEO))}))
            self.assertEqual(mode, self.gateway.calls[-1][3]["job"]["profile"])
            self.gateway.complete(job, "video/mp4", VIDEO, upscaled=True, gpus=[0], upscaleGpus=[1, 2, 3])
            done = self.api("jobs/"+job["localId"]+"/poll", {})
            self.assertEqual([1, 2, 3], done["result"]["upscaleGpus"])
            saved = next(x for x in self.api("state")["jobs"] if x["localId"] == job["localId"])
            self.assertEqual([1, 2, 3], saved["result"]["upscaleGpus"])
        job = self.api("media/submit", dict(kind="media", job=dict(capability="video_upscale", profile="restore"),
                                           files={"video":dict(mime="video/mp4", data=b64(VIDEO))}))
        self.gateway.complete(job, upscaleGpus=[], gpus=[0])
        self.gateway.jobs[job["statusUrl"]]["mediaMeta"] = {"upscaleGpus":[2, 4], "secret":"ignored"}
        done = self.api("jobs/"+job["localId"]+"/poll", {})
        self.assertEqual([2, 4], done["result"]["upscaleGpus"])
        self.assertNotIn("secret", done["result"])
        self.assertEqual((300, 9000, 2073600, 2048), server.video_limits(None, "upscale"))

    def test_extract_audio_cancel_and_local_trim_unavailable(self):
        self.configure()
        j=self.api("media/extract",{"text":"复制分享内容 https://example.test/video"})
        self.assertEqual("extract",j["kind"])
        self.assertTrue(self.gateway.calls[-1][0].endswith("/v1/extract/video"))
        self.gateway.complete(j,"video/mp4",VIDEO)
        self.assertEqual("completed",self.api("jobs/"+j["localId"]+"/poll",{})["status"])
        j=self.api("media/submit",{"kind":"media","job":{"capability":"tts","profile":"voxcpm2","prompt":"你好"}})
        self.gateway.complete(j,"audio/wav",AUDIO)
        a=self.api("jobs/"+j["localId"]+"/poll",{})["artifacts"][0]
        self.assertEqual(AUDIO,self.request(a["url"])[2])
        j=self.codex()
        self.assertEqual("cancelled",self.api("jobs/"+j["localId"]+"/cancel",{})["status"])
        with patch("server.resolve_ffmpeg",return_value=None):
            self.assertEqual({"available":False},self.api("local/trim-video",{}))

    def test_bundled_ffmpeg_trim_and_state(self):
        def convert(cmd, **kwargs):
            self.assertEqual(cmd[0], "bundled-ffmpeg")
            self.assertIn("libx264", cmd)
            self.assertTrue(kwargs["check"])
            Path(cmd[-1]).write_bytes(VIDEO)
        with patch("server.resolve_ffmpeg", side_effect=lambda **kw: ("bundled-ffmpeg", "bundled") if kw else "bundled-ffmpeg"), \
                patch("server.subprocess.run", side_effect=convert):
            state = self.api("state")
            self.assertTrue(state["ffmpegAvailable"])
            self.assertEqual(state["ffmpegSource"], "bundled")
            result = self.api("local/trim-video", {"mime":"video/mp4", "dataBase64":b64(VIDEO), "startSec":0, "endSec":2})
            self.assertEqual(result, {"available":True, "mime":"video/mp4", "dataBase64":b64(VIDEO)})

    def test_trim_mode_duration_and_frame_limits(self):
        store = self.server.store
        with patch("server.resolve_ffmpeg", return_value="ffmpeg"), patch("server.subprocess.run") as convert:
            convert.side_effect = lambda cmd, **kw: Path(cmd[-1]).write_bytes(VIDEO)
            for mode in ("swap", "refine", "upscale"):
                for duration in (40, 180, 300):
                    self.assertTrue(store.trim_video(dict(studioMode=mode, endSec=duration, dataBase64=b64(VIDEO)))["available"])
                    cmd = convert.call_args.args[0]
                    self.assertEqual("9000", cmd[cmd.index("-frames:v")+1])
                with self.assertRaises(server.Error):
                    store.trim_video(dict(studioMode=mode, endSec=300.01, dataBase64=b64(VIDEO)))
            self.assertTrue(store.trim_video(dict(studioMode="wan_refine", endSec=20, dataBase64=b64(VIDEO)))["available"])
            cmd = convert.call_args.args[0]
            self.assertEqual("480", cmd[cmd.index("-frames:v")+1])
            for mode, duration in (("wan_refine", 20.01), (None, 11)):
                with self.assertRaises(server.Error):
                    store.trim_video(dict(studioMode=mode, endSec=duration, dataBase64=b64(VIDEO)))
            store.catalogs["mediaCatalog"] = {"limits":{"studio_max_seconds":120}}
            with self.assertRaises(server.Error):
                store.trim_video(dict(studioMode="swap", endSec=121, dataBase64=b64(VIDEO)))

    def test_large_media_upload_and_catalog_body_limit(self):
        # Exercise the actual decoder and encoded envelope, but avoid persisting fixture assets.
        store = self.server.store
        body = {"kind":"studio","job":{"task":"video.studio","mode":"upscale","consent":True,"upscale":True},
                "files":{"video":{"mime":"video/mp4","data":b64(bytes(90*server.MIB))},
                         "audio":{"mime":"audio/wav","data":b64(bytes(2*server.MIB))}}}
        with patch.object(store, "submit", return_value={"status":"queued"}) as submit:
            self.assertEqual({"status":"queued"},store.media(body))
            self.assertLess(len(server.pack_json(submit.call_args.args[3])),128*server.MIB)
            submit.reset_mock()
            store.catalogs["mediaCatalog"] = {"limits":{"max_body_bytes":64*server.MIB}}
            with self.assertRaises(server.Error):
                store.media(body)
            store.catalogs["mediaCatalog"] = None
            body["files"]["audio"]["data"] = b64(bytes(2*server.MIB+1))
            with self.assertRaises(server.Error):
                store.media(body)
            submit.assert_not_called()
        self.assertEqual(128*server.MIB,server.MAX_BODY)
        self.assertEqual(512*server.MIB,server.MAX_ARTIFACT)

    def test_local_asr_routes_and_history(self):
        from test_local_asr import FILES, FIXTURES, Response, wav_bytes
        manager = self.server.store.asr
        with patch("local_asr.MODEL_FILES", FILES), patch("local_asr.native_available", return_value=True), \
                patch("local_asr._open_model", side_effect=lambda url, _: Response(FIXTURES[url.rsplit('/',1)[-1]])):
            initial = self.api("local/asr/status")
            self.assertTrue(initial["nativeAvailable"])
            self.assertFalse(initial["downloaded"])
            self.assertEqual(initial, self.api("state")["asr"])
            self.api("local/asr/download", {})
            manager._thread.join(5)
            self.assertTrue(self.api("local/asr/status")["downloaded"])
            self.api("local/asr/cancel", {})
            request = {"mime":"audio/wav", "dataBase64":b64(wav_bytes())}
            result = {"text":"你好 Hello!", "seconds":0.123, "engine":"sensevoice-small-int8"}
            with patch.object(manager, "transcribe_bytes", return_value=result) as recognize:
                self.assertEqual(result, self.api("local/asr/transcribe", request))
                recognize.assert_called_with(wav_bytes(), "audio/wav", "zh")
                self.assertEqual([], self.api("state")["jobs"])
                reply = self.api("local/asr/transcribe", dict(request, language="auto", saveToHistory=True, taskLabel="离线语音识别"))
                recognize.assert_called_with(wav_bytes(), "audio/wav", "auto")
                job = self.api("state")["jobs"][0]
                self.assertEqual(job["localId"], reply["localId"])
                self.assertEqual(job["kind"], "local_asr")
                self.assertEqual(job["engineTag"], "media")
                self.assertEqual(job["engine"], "media")
                self.assertEqual(job["status"], "completed")
                self.assertEqual(job["result"], result)
                self.assertEqual(wav_bytes(), self.request(job["references"][0]["url"])[2])
                self.assertEqual(self.api("jobs/"+job["localId"]+"/poll", {}), job)
                self.api("local/asr/transcribe", dict(request, mime="image/png"), status=400)
                self.api("local/asr/transcribe", dict(request, saveToHistory="true"), status=400)
                self.api("local/asr/transcribe", dict(request, language="en"), status=400)
                self.assertEqual(recognize.call_count, 2)
            self.assertFalse(self.api("local/asr/model", {}, method="DELETE")["downloaded"])
            self.api("local/asr/transcribe", request, status=400)
            self.api("local/asr/download", {}, headers={"Origin":"https://evil.example"}, status=403)
        self.assertEqual(self.gateway.calls, [])

    def test_voice_library_crud_reopen_and_clear(self):
        item = self.api("voices", dict(name="侯亮平", transcript="原文", mime="audio/mpeg", dataBase64=b64(AUDIO)))
        self.assertEqual(len(AUDIO), item["size"])
        self.assertEqual(AUDIO, self.request(item["url"])[2])
        self.assertEqual("audio/mpeg", self.request(item["url"])[1]["Content-Type"])
        self.assertEqual(206, self.request(item["url"], headers={"Range":"bytes=0-3"})[0])
        self.assertEqual([item], self.api("state")["voices"])
        self.assertEqual(2*len(AUDIO), self.api("state")["storageBytes"])
        self.assertEqual([item], server.Store(self.home, self.gateway).voices)
        route = "voices/"+item["id"]
        edited = self.api(route, dict(name="新名称", transcript="新原文"), method="PUT")
        self.assertEqual("新名称", edited["name"])
        self.assertEqual("新原文", edited["transcript"])
        self.assertEqual(item["filename"], edited["filename"])
        replacement = self.api(route, dict(mime="audio/wav", dataBase64=b64(b"new audio")), method="PUT")
        self.assertEqual(item["id"], replacement["id"])
        self.assertEqual(404, self.request(item["url"])[0])
        self.assertEqual(b"new audio", self.request(replacement["url"])[2])
        self.api(route, dict(transcript="x"*1001), method="PUT", status=400)
        self.api("voices", dict(name="bad", mime="image/png", dataBase64=b64(PNG)), status=400)
        self.api("voices", dict(name="", mime="audio/wav", dataBase64=b64(AUDIO)), status=400)
        self.configure()
        submitted = self.api("media/submit", dict(kind="studio", job=dict(task="audio.clone",prompt="hello",consent=True),
            files={"audio":dict(mime=replacement["mime"],data=b64(b"new audio"))}))
        self.assertEqual(b"new audio", self.request(submitted["references"][0]["url"])[2])
        after = self.api("jobs/clear", {})
        self.assertEqual([replacement], after["voices"])
        self.assertEqual([], after["jobs"])
        self.assertEqual(2*len(b"new audio"), after["storageBytes"])
        self.assertEqual(404, self.request("/media/voices/..")[0])
        self.api(route, {}, method="DELETE")
        self.assertEqual([], self.api("state")["voices"])
        self.assertEqual(404, self.request(replacement["url"])[0])

    def test_audio_clone_routing_validation_retry_and_download(self):
        self.configure()
        spec = dict(task="audio.clone", prompt="朗读", prompt_text="参考原文", seed=42, consent=True)
        files = {"audio":dict(mime="audio/wav", data=b64(AUDIO))}
        body = dict(kind="studio", job=spec, files=files)
        for changes in (dict(consent=False),dict(prompt=""),dict(prompt="x"*501),dict(prompt_text="x"*1001),dict(seed=True)):
            self.api("media/submit", dict(body, job=dict(spec,**changes)), status=400)
        self.api("media/submit", dict(body, files={}), status=400)
        self.api("media/submit", dict(body, kind="media"), status=400)
        self.api("media/submit", dict(body, files={"audio":dict(mime="image/png",data=b64(PNG))}), status=400)
        job = self.api("media/submit", body)
        self.assertEqual("studio", job["credential"])
        self.assertEqual("studio-fixture-private",self.gateway.calls[-1][2])
        self.assertEqual(spec,self.gateway.calls[-1][3]["job"])
        self.assertNotIn("consent",job["retry"]["job"])
        self.gateway.jobs[job["statusUrl"]] = {"status":"failed"}
        job = self.api("jobs/"+job["localId"]+"/poll",{})
        self.assertTrue(job["canRetry"])
        route = "jobs/"+job["localId"]+"/retry"
        self.api(route,{},status=409)
        retry = self.api(route,dict(consentConfirmed=True))
        self.assertEqual(spec,self.gateway.calls[-1][3]["job"])
        self.assertEqual(files,self.gateway.calls[-1][3]["files"])
        self.gateway.complete(retry,"audio/wav",AUDIO)
        done = self.api("jobs/"+retry["localId"]+"/poll",{})
        self.assertEqual("completed",done["status"])
        self.assertEqual(AUDIO,self.request(done["artifacts"][0]["url"])[2])

    def test_ten_minute_director_and_long_llm(self):
        self.configure()
        # 120 valid shots: 90 * 124 + 30 * 107 = 14370 frames (exactly 14400 is not on this lattice).
        shots = [dict(prompt="scene",frames=124)]*90 + [dict(prompt="scene",frames=107)]*30
        spec = dict(capability="director",profile="h3md",width=832,height=480,shots=shots)
        self.api("media/submit",dict(kind="media",job=spec))
        self.assertEqual(120,len(self.gateway.calls[-1][3]["job"]["shots"]))
        exact = [dict(prompt="scene",frames=192)]*75
        self.api("media/submit",dict(kind="media",job=dict(spec,shots=exact)))
        self.assertEqual(14400,sum(x["frames"] for x in self.gateway.calls[-1][3]["job"]["shots"]))
        self.api("media/submit",dict(kind="media",job=dict(spec,shots=shots+[dict(prompt="extra",frames=39)])),status=400)
        self.api("media/submit",dict(kind="media",job=dict(spec,shots=[dict(prompt="scene",frames=243)]*60)),status=400)
        self.api("media/submit",dict(kind="llm",job=dict(profile="local-model",prompt="script",max_tokens=16384)))
        self.assertEqual(16384,self.gateway.calls[-1][3]["job"]["max_tokens"])

    def test_director_shots_and_studio_frame_contract(self):
        self.configure()
        spec={"capability":"director","profile":"h3md_ref","width":832,"height":480,
              "characters":[{"id":"deer","name":"小鹿","slot":"ref0"}],
              "shots":[{"prompt":"<Picture 1> 跑过森林","frames":124,"images":["deer"]},
                       {"prompt":"森林全景","frames":73,"images":[]}],"seed":42}
        body={"kind":"media","job":spec,"files":{"ref0":{"mime":"image/png","data":b64(PNG)}},
              "engineTag":"workflow","taskLabel":"导演模式","upscale":{"enabled":True,"mode":"fast"}}
        job=self.api("media/submit",body)
        self.assertEqual("workflow",job["engineTag"])
        self.assertEqual(spec,self.gateway.calls[-1][3]["job"])
        spec["shots"][0]["frames"]=40
        self.api("media/submit",body,status=400)
        spec["shots"][0]["frames"]=124
        spec["shots"][0]["images"]=["unknown"]
        self.api("media/submit",body,status=400)
        spec["shots"][0]["images"]=["deer"]
        spec["shots"]=[{"prompt":"scene","frames":243}]*60
        self.api("media/submit",body,status=400)
        studio={"kind":"studio","job":{"task":"video.studio","mode":"wan_refine","algorithm":"v4","variant":"1a",
                                      "consent":True,"upscale":False,"prompt":"动作","frames":81,"active_frames":65},
                "files":{"video":{"mime":"video/mp4","data":b64(VIDEO)},
                         "ref0":{"mime":"image/png","data":b64(PNG)},"actor":{"mime":"image/png","data":b64(PNG)}}}
        self.api("media/submit",studio)
        self.assertEqual(65,self.gateway.calls[-1][3]["job"]["active_frames"])
        studio["job"]["frames"]=85
        self.api("media/submit",studio,status=400)

    def test_h3_catalog_loras_and_eros_profiles_round_trip(self):
        self.configure()
        loras = [{"name": "H3_Motion_BoosterV2.safetensors", "strength": 0.6}]
        catalog = {"tasks": {}, "routes": {"text_to_video": {"h3": "h3", "h3_eros": "eros"},
                   "director": {"h3md": "base", "h3md_ref_eros": "refs"}},
                   "h3_loras": [{"name": loras[0]["name"], "label": "Motion Booster", "default_strength": 0.6}]}
        self.gateway.override = catalog
        self.assertEqual(catalog, self.api("media/refresh", {}))
        self.assertEqual(catalog["h3_loras"], self.server.store.catalogs["mediaCatalog"]["h3_loras"])
        self.assertEqual(catalog["h3_loras"], self.api("state")["mediaCatalog"]["h3_loras"])
        spec = dict(capability="text_to_video", profile="h3_eros", prompt="scene", frames=73, loras=loras)
        job = self.api("media/submit", dict(kind="media", job=spec))
        self.assertEqual(spec, self.gateway.calls[-1][3]["job"])
        self.assertEqual(loras, job["retry"]["job"]["loras"])
        self.api("media/submit", dict(kind="media", job=dict(spec, loras=[])))
        self.assertNotIn("loras", self.gateway.calls[-1][3]["job"])
        shots = [dict(prompt="first", frames=73), dict(prompt="second", frames=73, transition="continue")]
        director = dict(capability="director", profile="h3md_ref_eros", shots=shots, loras=loras,
                        characters=[dict(id="c", name="Cast", slot="ref0")])
        body = dict(kind="media", job=director, files={"ref0":dict(mime="image/png", data=b64(PNG))})
        result = self.api("media/submit", body)
        self.assertEqual(director, self.gateway.calls[-1][3]["job"])
        self.assertEqual(director, result["retry"]["job"])
        self.assertEqual(124, sum(x["frames"] for x in shots)-22)
        self.api("media/submit", dict(kind="media", job=dict(director, profile="h3md_eros", characters=[])))
        for invalid in (None, {}, [dict(name="x", strength=True)], [dict(name="x", strength=3)],
                        [dict(name="x", strength=-0.1)], [dict(name=" ", strength=1)], loras * 2,
                        [dict(name=str(i), strength=1) for i in range(7)]):
            self.api("media/submit", dict(kind="media", job=dict(spec, loras=invalid)), status=400)
        for capability, profile in (("motion_transfer", "wan"), ("text_to_image", "flux"), ("tts", "voxcpm2")):
            self.api("media/submit", dict(kind="media", job=dict(spec, capability=capability, profile=profile)), status=400)
        self.api("media/submit", dict(body, job=dict(director, profile="h3md_eros")), status=400)
        for invalid in (float("nan"), float("inf"), float("-inf")):
            with self.assertRaises(server.Error):
                server.validate_media_job("media", dict(spec, loras=[dict(name="x", strength=invalid)]), {})

    def test_director_shot_transitions_are_optional_and_validated(self):
        self.configure()
        shots = [dict(prompt="scene 1", frames=73, transition="continue"),
                 dict(prompt="scene 2", frames=73, transition="cut"),
                 dict(prompt="scene 3", frames=73)]
        spec = dict(capability="director", profile="h3md", width=832, height=480, shots=shots)
        body = dict(kind="media", job=spec)
        job = self.api("media/submit", body)
        self.assertEqual(spec, self.gateway.calls[-1][3]["job"])
        self.assertEqual(shots, job["retry"]["job"]["shots"])
        calls = len(self.gateway.calls)
        for invalid in ("", "CUT", "fade", None, False, 1, [], {}):
            with self.subTest(transition=invalid):
                error = self.api("media/submit", dict(body, job=dict(spec, shots=[
                    shots[0], dict(shots[1], transition=invalid)])), status=400)
                self.assertIn("transition", error["error"])
        self.assertEqual(calls, len(self.gateway.calls))

    def test_voice_pack_stream_routes_and_polish(self):
        store = self.server.store
        status = self.api("local/voice-pack/status")
        self.assertIn("streaming", status["asr"])
        self.assertIn("sensevoice", status["asr"])
        with patch.object(store.streaming, "warmup", return_value={"warming": True}) as warm:
            self.assertTrue(self.api("local/asr/warmup", {"language":"auto"})["warming"])
            warm.assert_called_once_with("auto")
        self.api("local/asr/warmup", {"language":"invalid"}, status=400)
        self.api("local/asr/stream/start", {"language":"invalid"}, status=400)
        self.assertIn("polish", status)
        with patch.object(store.asr, "status", return_value={"downloaded": True}), \
                patch.object(store.asr, "transcribe_samples", return_value="你好。") as transcribe:
            sid = self.api("local/asr/stream/start", {"language":"auto"})["sessionId"]
            preview = self.api("local/asr/stream/chunk", {"sessionId": sid, "dataBase64": b64(b"\0\x40"*10000)})
            self.assertEqual(preview["partialText"], "你好。")
            self.assertEqual(preview["peak"], .5)
            self.assertTrue(preview["speechDetected"])
            transcribe.assert_called_with([.5]*10000, "auto")
            self.assertEqual(self.api("local/asr/stream/finish", {"sessionId": sid})["rawText"], "你好。")
            self.api("local/asr/stream/finish", {"sessionId": sid}, status=400)
            sid = self.api("local/asr/stream/start", {})["sessionId"]
            self.api("local/asr/stream/chunk", {"sessionId": sid, "dataBase64": "invalid"}, status=400)
            self.api("local/asr/stream/cancel", {"sessionId": sid})
        result = self.api("local/polish/run", {"text": "嗯嗯你好", "mode": "rule"})
        self.assertEqual(result["polishedText"], "你好")
        self.assertEqual(result["engine"], "rule")
        self.api("local/polish/run", {"text": "测试", "mode": "bad"}, status=400)
        self.api("local/polish/run", {"text": "测试"}, headers={"Origin":"https://evil.example"}, status=403)
        for model in (store.asr, store.streaming.model, store.polish):
            self.enterContext(patch.object(model, "native_available", return_value=True))
            self.enterContext(patch.object(model, "start_download"))
        self.api("local/voice-pack/download-all", {})
        for model in (store.asr, store.streaming.model, store.polish):
            model.start_download.assert_called_once()
        self.assertEqual(self.gateway.calls, [])

    def test_bad_upstream_links_and_failure_message(self):
        self.configure()
        self.gateway.override={"jobId":"job","status":"queued","statusUrl":"https://evil.example/v1/jobs/job"}
        failed = self.api("codex/submit",{"mode":"text","model":"model-id","prompt":"test"})
        self.assertEqual("failed", failed["status"])
        self.assertTrue(failed["canRetry"])
        j=self.codex()
        self.gateway.jobs[j["statusUrl"]]={"status":"completed","result":{"artifacts":[
            {"kind":"image","mimeType":"image/png","downloadUrl":"https://evil.example/v1/jobs/job/artifacts/0"}]}}
        n=len(self.gateway.calls)
        self.api("jobs/"+j["localId"]+"/poll",{},status=502)
        self.assertEqual(n+1,len(self.gateway.calls))
        self.gateway.jobs[j["statusUrl"]]={"status":"failed","result":{"error":{"code":"BUSY","message":"codex-fixture-private"}}}
        failed=self.api("jobs/"+j["localId"]+"/poll",{})
        self.assertNotIn("fixture-private",json.dumps(failed))
        self.assertEqual("failed",failed["status"])

    def test_retention_persistence_and_clear(self):
        self.configure()
        self.api("settings/storage",{"keepAllJobs":True})
        draft = {"workflowDraft":{"tab":"script"}, "draftFiles":{"cast0":{"mime":"image/png","data":b64(PNG)}}}
        oldest=self.codex(**draft)
        for _ in range(31):
            self.codex("text", **draft)
        self.assertEqual(32,len(self.api("state")["jobs"]))
        self.api("settings/storage",{"keepAllJobs":False})
        self.assertEqual(30,len(self.api("state")["jobs"]))
        self.assertFalse((self.home/"references"/oldest["references"][0]["filename"]).exists())
        self.assertFalse((self.home/"references"/oldest["draftReferences"][0]["filename"]).exists())
        reopened=server.Store(self.home,self.gateway)
        self.assertEqual(30,len(reopened.jobs))
        self.assertEqual(0,len(self.api("jobs/clear",{})["jobs"]))
        self.assertFalse(list((self.home/"references").iterdir()))

    def test_character_crud_artifact_import_and_persistence(self):
        self.configure()
        self.api("characters/groups",{"name":"森林"})
        self.api("characters/groups",{"name":"海洋"})
        item=self.api("characters/items",{"group":"森林","name":"小鹿","prompt":"棕色","sourceEngine":"import","mime":"image/png","dataBase64":b64(PNG)})
        self.api("characters/groups",{"name":"森林"},method="DELETE",status=400)
        j=self.codex()
        self.gateway.complete(j,"image/png",PNG)
        a=self.api("jobs/"+j["localId"]+"/poll",{})["artifacts"][0]
        replaced=self.api("characters/items/"+item["id"],{"name":"小鹿二号","group":"海洋","fromArtifact":a["filename"]},method="PUT")
        self.assertEqual("海洋",replaced["group"])
        self.assertEqual(PNG,self.request(replaced["url"])[2])
        self.assertFalse((self.home/"characters"/item["filename"]).exists())
        self.api("characters/groups",{"name":"森林"},method="DELETE")
        self.api("jobs/clear",{})
        self.assertEqual(PNG,self.request(replaced["url"])[2])
        self.assertEqual("小鹿二号",server.Store(self.home,self.gateway).characters["items"][0]["name"])
        self.api("characters/items/"+item["id"],{},method="DELETE")
        self.api("characters/groups",{"name":"海洋"},method="DELETE")
        self.assertEqual({"groups":[],"items":[]},self.api("state")["characters"])

    def library_folder(self, name, parent=None):
        return self.api("library/folders", dict(name=name, parentId=parent))["folder"]

    def library_item(self, **body):
        return self.api("library/items", body)["item"]

    def test_library_folder_tree_create_rename_move_and_persist(self):
        initial = self.api("state")["library"]
        self.assertEqual(dict(version=1, migratedLegacy=True, folders=[], items=[]), initial)
        root = self.library_folder("  Assets  ")
        other = self.library_folder("Other")
        child = self.library_folder("Images", root["id"])
        self.assertRegex(root["id"], r"^[a-f0-9]{32}$")
        self.assertEqual("Assets", root["name"])
        self.assertIsNone(root["parentId"])
        self.assertEqual(root["id"], child["parentId"])
        self.library_folder("Images", other["id"])
        route = "library/folders/"+child["id"]
        self.api(route, dict(parentId=other["id"]), method="PUT", status=400)
        result = self.api(route, dict(name=" Drawings ", parentId=other["id"]), method="PUT")
        moved = result["folder"]
        self.assertEqual((child["id"], "Drawings", other["id"], child["created"]),
                         (moved["id"], moved["name"], moved["parentId"], moved["created"]))
        self.assertGreaterEqual(moved["updated"], child["updated"])
        self.assertEqual(result["library"], self.api("state")["library"])
        self.assertEqual(result["library"], server.Store(self.home, self.gateway).public_library())
        self.api(route, dict(parentId=None), method="PUT")
        for body in ({"name":" assets "}, {"name":" "}, {"name":"x"*81}, {"name":3},
                     {"name":"valid", "parentId":"f"*32}, {"name":"valid", "parentId":[]}):
            self.api("library/folders", body, status=400)
        self.api("library/folders/"+"f"*32, {"name":"missing"}, method="PUT", status=404)

    def test_library_folder_depth_and_cycle_guards_cover_moved_subtrees(self):
        chain = [self.library_folder("depth 1")]
        for depth in range(2, 9):
            chain.append(self.library_folder("depth "+str(depth), chain[-1]["id"]))
        self.api("library/folders", dict(name="depth 9", parentId=chain[-1]["id"]), status=400)
        root, middle, leaf = chain[0], chain[3], chain[-1]
        for folder, parent in ((root, root), (root, leaf), (middle, leaf)):
            self.api("library/folders/"+folder["id"], dict(parentId=parent["id"]), method="PUT", status=400)
        extra = self.library_folder("extra")
        self.api("library/folders/"+root["id"], dict(parentId=extra["id"]), method="PUT", status=400)
        # Moving a subtree must validate descendants, not just the moved node.
        self.api("library/folders/"+middle["id"], dict(parentId=extra["id"]), method="PUT")
        self.api("library/folders/"+extra["id"], dict(parentId=chain[2]["id"]), method="PUT", status=400)
        self.assertEqual(9, len(self.api("state")["library"]["folders"]))

    def test_library_folder_delete_modes_and_sibling_collision(self):
        root = self.library_folder("root")
        victim = self.library_folder("victim", root["id"])
        existing = self.library_folder("Gallery", root["id"])
        self.library_folder("gallery (2)", root["id"])
        nested = self.library_folder("gallery", victim["id"])
        deep = self.library_folder("deep", nested["id"])
        direct = self.library_item(type="text", text="direct", folderId=victim["id"])
        media = self.library_item(type="image", mime="image/png", dataBase64=b64(PNG), folderId=deep["id"])
        route = "library/folders/"+victim["id"]
        self.api(route, dict(mode="reject_nonempty"), method="DELETE", status=400)
        self.api(route, dict(mode="invalid"), method="DELETE", status=400)
        after = self.api(route, method="DELETE")["library"]  # default move_to_parent
        folders = {f["id"]:f for f in after["folders"]}
        self.assertNotIn(victim["id"], folders)
        self.assertEqual("gallery (3)", folders[nested["id"]]["name"])
        self.assertEqual(root["id"], folders[nested["id"]]["parentId"])
        self.assertEqual(nested["id"], folders[deep["id"]]["parentId"])
        self.assertEqual(root["id"], next(i for i in after["items"] if i["id"] == direct["id"])["folderId"])
        self.assertEqual(PNG, self.request(media["url"])[2])
        self.api("library/folders/"+existing["id"], dict(mode="reject_nonempty"), method="DELETE")
        after = self.api("library/folders/"+nested["id"], dict(mode="delete_all"), method="DELETE")["library"]
        self.assertEqual([direct["id"]], [i["id"] for i in after["items"]])
        self.assertNotIn(deep["id"], [f["id"] for f in after["folders"]])
        self.assertFalse((self.home/"library"/media["filename"]).exists())
        self.assertEqual(404, self.request(media["url"])[0])
        after = self.api("library/folders/"+root["id"], dict(mode="move_to_parent"), method="DELETE")["library"]
        self.assertIsNone(after["items"][0]["folderId"])
        self.assertIsNone(after["folders"][0]["parentId"])

    def test_library_text_crud_and_validation(self):
        folder = self.library_folder("Notes")
        text = "  "+"长文本"*20+"\n"
        source = dict(module="codex", role="output", taskLabel="创作", jobId="local-job")
        item = self.library_item(type="text", text=text, tags=[" tag ", "tag", "标签", " "], source=source)
        self.assertEqual(text, item["text"])
        self.assertEqual(text.strip()[:32], item["title"])
        self.assertEqual(["tag", "标签"], item["tags"])
        self.assertEqual(source, item["source"])
        self.assertTrue(item["favorite"])
        self.assertTrue(item["available"])
        self.assertNotIn("filename", item)
        self.assertEqual(0, self.api("state")["storageBytes"])
        route = "library/items/"+item["id"]
        result = self.api(route, dict(title=" revised ", text="updated", favorite=False,
                                      tags=["new"], folderId=folder["id"]), method="PUT")
        edited = result["item"]
        self.assertEqual(("revised", "updated", False, ["new"], folder["id"], item["created"]),
                         (edited["title"], edited["text"], edited["favorite"], edited["tags"], edited["folderId"], edited["created"]))
        self.assertEqual([edited], result["library"]["items"])
        for changes in (dict(text=" "), dict(text="x"*200001), dict(text=3), dict(title=[]),
                        dict(type="image"), dict(favorite="false"), dict(tags=[1]), dict(tags=["x"*41]),
                        dict(tags=[str(i) for i in range(21)]), dict(folderId="missing"),
                        dict(dataBase64=b64(PNG), mime="image/png")):
            self.api(route, changes, method="PUT", status=400)
        self.assertEqual([edited], self.api("state")["library"]["items"])
        self.api("library/items", dict(type="text"), status=400)
        self.api("library/items", dict(type="text", text="hi", source={"role":"unknown"}), status=400)
        self.api("library/items", dict(type="document", text="hi"), status=400)
        self.api(route, dict(folderId=None), method="PUT")
        self.assertEqual([], self.api(route, method="DELETE")["library"]["items"])
        self.api(route, {}, method="PUT", status=404)
        self.api(route, method="DELETE", status=404)

    def test_library_media_base64_range_availability_and_replacement(self):
        items = []
        for kind, mime, raw in (("image", "image/png", PNG), ("video", "video/webm", VIDEO),
                                ("audio", "audio/webm", AUDIO)):
            item = self.library_item(type=kind, mime=mime, dataBase64=b64(raw), text="note", favorite=False)
            items.append(item)
            self.assertEqual((mime, len(raw), True), (item["mime"], item["size"], item["available"]))
            self.assertEqual(raw, (self.home/"library"/item["filename"]).read_bytes())
            status, headers, body = self.request(item["url"], headers={"Range":"bytes=1-3"})
            self.assertEqual((206, mime, raw[1:4]), (status, headers["Content-Type"], body))
            self.assertEqual(f"bytes 1-3/{len(raw)}", headers["Content-Range"])
            self.assertEqual("bytes", headers["Accept-Ranges"])
            status, headers, body = self.request(item["url"], method="HEAD")
            self.assertEqual((200, mime, str(len(raw)), b""), (status, headers["Content-Type"], headers["Content-Length"], body))
            self.assertEqual(416, self.request(item["url"], headers={"Range":"bytes=999-"})[0])
        self.assertEqual(sum(i["size"] for i in items), self.api("state")["storageBytes"])
        old = items[0]
        route = "library/items/"+old["id"]
        updated = self.api(route, dict(title="picture", mime="image/jpeg", dataBase64=b64(b"new image")), method="PUT")["item"]
        self.assertEqual(old["id"], updated["id"])
        self.assertNotEqual(old["filename"], updated["filename"])
        self.assertEqual(b"new image", self.request(updated["url"])[2])
        self.assertEqual(404, self.request(old["url"])[0])
        (self.home/"library"/updated["filename"]).unlink()
        self.assertFalse(next(i for i in self.api("state")["library"]["items"] if i["id"] == old["id"])["available"])
        self.api(route, method="DELETE")
        for item in items[1:]:
            self.api("library/items/"+item["id"], method="DELETE")
            self.assertFalse((self.home/"library"/item["filename"]).exists())
        self.assertEqual(0, self.api("state")["storageBytes"])
        self.assertEqual([], list((self.home/"library").iterdir()))

    def test_library_media_imports_from_artifacts_and_job_references(self):
        self.configure()
        job = self.codex(workflowDraft={"tab":"kids"}, draftFiles={"cast0":{"mime":"image/png", "data":b64(PNG)}})
        self.gateway.complete(job, "image/png", PNG)
        job = self.api("jobs/"+job["localId"]+"/poll", {})
        library = [self.library_item(type="image", fromArtifact=job["artifacts"][0]["filename"]),
                   self.library_item(type="image", fromReference=job["references"][0]["url"]),
                   self.library_item(type="image", fromReference=job["draftReferences"][0]["filename"])]
        video = self.api("media/submit", dict(kind="media", job=dict(capability="text_to_video", profile="h3", prompt="scene", frames=73)))
        self.gateway.complete(video, "video/mp4", VIDEO)
        video = self.api("jobs/"+video["localId"]+"/poll", {})
        library.append(self.library_item(type="video", fromArtifact=video["artifacts"][0]["url"]))
        video_input = self.api("media/submit", dict(kind="media", job=dict(capability="video_upscale", profile="restore"),
                                                     files={"video":dict(mime="video/mp4", data=b64(VIDEO))}))
        library.append(self.library_item(type="video", fromReference=video_input["references"][0]["url"]))
        audio = self.api("media/submit", dict(kind="studio", job=dict(task="audio.clone", prompt="hi", consent=True),
                                               files={"audio":dict(mime="audio/wav", data=b64(AUDIO))}))
        library.append(self.library_item(type="audio", fromReference=audio["references"][0]["filename"]))
        self.gateway.complete(audio, "audio/wav", AUDIO)
        audio = self.api("jobs/"+audio["localId"]+"/poll", {})
        library.append(self.library_item(type="audio", fromArtifact=audio["artifacts"][0]))
        store = self.server.store
        ref, data = store.reference_file(job["draftReferences"][0]["url"])
        self.assertEqual(job["draftReferences"][0]["filename"], ref["filename"])
        self.assertEqual(PNG, data)
        # Both copy methods work for replacements as well as creates.
        route = "library/items/"+library[0]["id"]
        library[0] = self.api(route, dict(fromReference=job["references"][0]), method="PUT")["item"]
        route = "library/items/"+library[-1]["id"]
        library[-1] = self.api(route, dict(fromArtifact=audio["artifacts"][0]["filename"]), method="PUT")["item"]
        result = self.api("jobs/clear", {})
        self.assertEqual([], result["jobs"])
        self.assertEqual(library, result["library"]["items"])
        self.assertEqual(sum(i["size"] for i in library), result["storageBytes"])
        self.assertEqual([], list((self.home/"references").iterdir()))
        self.assertEqual([], list((self.home/"artifacts").iterdir()))
        for item, raw in zip(library, (PNG, PNG, PNG, VIDEO, VIDEO, AUDIO, AUDIO)):
            self.assertEqual(raw, self.request(item["url"])[2])
        self.api("library/items", dict(type="image", fromReference=job["references"][0]["filename"]), status=404)

    def test_library_rejects_invalid_media_and_unowned_files(self):
        for body in (dict(type="image"), dict(type="image", mime="image/png"),
                     dict(type="image", mime="image/png", dataBase64="not base64!"),
                     dict(type="audio", mime="image/png", dataBase64=b64(PNG)),
                     dict(type="image", mime="image/svg+xml", dataBase64=b64(PNG)),
                     dict(type="image", fromArtifact="no.png", fromReference="no.png"),
                     dict(type="video", text="x"*20001, mime="video/mp4", dataBase64=b64(VIDEO))):
            self.api("library/items", body, status=400)
        for directory, key in (("artifacts", "fromArtifact"), ("references", "fromReference")):
            (self.home/directory/"unowned.png").write_bytes(PNG)
            for filename in ("unowned.png", "../config.json", "/media/"+directory+"/%2e%2e"):
                self.api("library/items", dict(type="image", **{key:filename}), status=404)
        self.configure()
        job = self.codex()
        ref = job["references"][0]
        self.api("library/items", dict(type="audio", fromReference=ref["filename"]), status=400)
        (self.home/"references"/ref["filename"]).unlink()
        self.api("library/items", dict(type="image", fromReference=ref["filename"]), status=404)
        for path in ("/media/library/../config.json", "/media/library/%2e%2e", "/media/library/missing.png"):
            self.assertEqual(404, self.request(path)[0])
        self.assertEqual([], self.api("state")["library"]["items"])
        self.assertEqual([], list((self.home/"library").iterdir()))

    def test_library_failed_metadata_save_keeps_existing_media(self):
        store = self.server.store
        item = self.library_item(type="image", mime="image/png", dataBase64=b64(PNG))
        route = "/api/library/items/"+item["id"]
        with store.lock, patch.object(store, "save", side_effect=OSError("fixture failure")):
            with self.assertRaises(OSError):
                store.dispatch("PUT", route, dict(mime="image/jpeg", dataBase64=b64(b"replacement")))
            with self.assertRaises(OSError):
                store.dispatch("DELETE", route, {})
        self.assertEqual([item], self.api("state")["library"]["items"])
        self.assertEqual([item["filename"]], [p.name for p in (self.home/"library").iterdir()])
        self.assertEqual(PNG, self.request(item["url"])[2])

    def test_library_legacy_migration_is_idempotent_and_handles_missing_media(self):
        with tempfile.TemporaryDirectory() as home:
            home = Path(home)
            for directory, name, raw in (("characters", "character.png", PNG), ("voices", "voice.wav", AUDIO)):
                (home/directory).mkdir()
                (home/directory/name).write_bytes(raw)
            char = dict(id="a"*32, name="小鹿", group="森林", prompt="棕色", filename="character.png", mime="image/png")
            voice = dict(id="b"*32, name="参考", transcript="原文", filename="voice.wav", mime="audio/wav", size=len(AUDIO), created=1)
            missing = dict(char, id="c"*32, name="missing", filename="deleted.png")
            (home/"characters.json").write_bytes(server.pack_json(dict(groups=["森林", "空分组"], items=[char, missing])))
            (home/"voices.json").write_bytes(server.pack_json([voice]))
            store = server.Store(home, self.gateway)
            library = store.public_library()
            self.assertTrue(library["migratedLegacy"])
            folders = {f["name"]:f for f in library["folders"]}
            self.assertEqual({"角色 IP", "森林", "空分组", "音色素材"}, set(folders))
            self.assertEqual(folders["角色 IP"]["id"], folders["森林"]["parentId"])
            characters = {i["legacyCharacterId"]:i for i in library["items"] if "legacyCharacterId" in i}
            saved = characters[char["id"]]
            self.assertEqual(("image", "小鹿", "棕色", ["角色", "森林"], folders["森林"]["id"]),
                             (saved["type"], saved["title"], saved["text"], saved["tags"], saved["folderId"]))
            self.assertEqual(PNG, (home/"library"/saved["filename"]).read_bytes())
            self.assertEqual(dict(module="kids", role="import", taskLabel="IP 角色"), saved["source"])
            self.assertFalse(characters[missing["id"]]["available"])
            saved_voice = next(i for i in library["items"] if i.get("legacyVoiceId") == voice["id"])
            self.assertEqual(("audio", "参考", "原文", ["音色"], 1),
                             (saved_voice["type"], saved_voice["title"], saved_voice["text"], saved_voice["tags"], saved_voice["created"]))
            self.assertEqual(AUDIO, (home/"library"/saved_voice["filename"]).read_bytes())
            self.assertEqual(dict(module="media", role="import", taskLabel="参考音色"), saved_voice["source"])
            self.assertEqual(library, server.Store(home, self.gateway).public_library())
            # Simulate an interruption immediately before the migration marker was saved.
            store.save("library", dict(store.library, migratedLegacy=False))
            retried = server.Store(home, self.gateway).public_library()
            self.assertEqual([i["id"] for i in library["items"]], [i["id"] for i in retried["items"]])
            self.assertEqual(library["folders"], retried["folders"])
            self.assertEqual(2, len(list((home/"library").iterdir())))

    def test_library_legacy_sync_updates_in_place_and_delete_is_independent(self):
        self.api("characters/groups", {"name":"A"})
        self.api("characters/groups", {"name":"B"})
        character = self.api("characters/items", dict(name="old", group="A", prompt="description", mime="image/png", dataBase64=b64(PNG)))
        voice = self.api("voices", dict(name="voice", transcript="hello", mime="audio/wav", dataBase64=b64(AUDIO)))
        initial = self.api("state")["library"]
        self.assertEqual(2, len(initial["items"]))
        mirror_char, mirror_voice = initial["items"]
        self.api("library/items/"+mirror_char["id"], dict(favorite=False), method="PUT")
        self.api("characters/items/"+character["id"], dict(name="new", group="B", prompt="new prompt",
                                                          mime="image/jpeg", dataBase64=b64(b"new picture")), method="PUT")
        self.api("voices/"+voice["id"], dict(name="new voice", transcript="new text", mime="audio/webm",
                                            dataBase64=b64(b"new audio")), method="PUT")
        updated = self.api("state")["library"]
        self.assertEqual(2, len(updated["items"]))
        char, audio = updated["items"]
        self.assertEqual((mirror_char["id"], character["id"], "new", "new prompt", False),
                         (char["id"], char["legacyCharacterId"], char["title"], char["text"], char["favorite"]))
        self.assertEqual("B", next(f["name"] for f in updated["folders"] if f["id"] == char["folderId"]))
        self.assertEqual((mirror_voice["id"], voice["id"], "new voice", "new text"),
                         (audio["id"], audio["legacyVoiceId"], audio["title"], audio["text"]))
        for old, new, raw in ((mirror_char, char, b"new picture"), (mirror_voice, audio, b"new audio")):
            self.assertEqual(404, self.request(old["url"])[0])
            self.assertEqual(raw, self.request(new["url"])[2])
        self.api("characters/items/"+character["id"], method="DELETE")
        self.api("voices/"+voice["id"], method="DELETE")
        self.assertEqual(updated, self.api("state")["library"])
        self.assertEqual(updated, server.Store(self.home, self.gateway).public_library())

    def test_ip_group_creation_is_idempotent_and_discovery_history_persists(self):
        self.configure()
        for name in ("小马宝莉", " 小马宝莉 ", "小马宝莉"):
            self.assertEqual(["小马宝莉"], self.api("characters/groups", {"name":name})["groups"])
        draft = {"tab":"kids", "kidsTab":"library", "ipName":"小马宝莉", "ipNotes":"3D 动画",
                 "ipCount":8, "sheetStyle":"expressions",
                 "discoverText":{"engine":"codex","model":"model-id","effort":"high"}}
        for engine in ("codex", "llm"):
            draft["discoverText"]["engine"] = engine
            extra = {"engineTag":"workflow", "taskLabel":"IP 角色发现", "workflowDraft":draft}
            if engine == "codex":
                job = self.api("codex/submit", {"mode":"text","model":"model-id","prompt":"roster",**extra})
            else:
                job = self.api("media/submit", {"kind":"llm","job":{"profile":"local-model","prompt":"roster"},**extra})
            self.assertEqual(draft, job["workflowDraft"])
            self.assertEqual(draft, job["retry"]["workflowDraft"])
            self.assertNotIn("workflowDraft", self.gateway.calls[-1][3])
            self.api("jobs/"+job["localId"]+"/cancel", {})
            retry = self.api("jobs/"+job["localId"]+"/retry", {})
            self.assertEqual("IP 角色发现", retry["taskLabel"])
            self.assertEqual(draft, retry["workflowDraft"])
            self.api("jobs/"+retry["localId"]+"/cancel", {})
            persisted = server.Store(self.home, self.gateway)
            self.assertEqual(["小马宝莉"], persisted.characters["groups"])
            self.assertEqual(draft, persisted.find(retry["localId"])["workflowDraft"])

    def test_offline_katex_resources_and_csp(self):
        prefix = "/vendor/katex/"
        for name, mime in (("katex.min.js", "application/javascript; charset=utf-8"),
                           ("katex.min.css", "text/css; charset=utf-8"),
                           ("fonts/KaTeX_Main-Regular.woff2", "font/woff2"),
                           ("LICENSE", "text/plain; charset=utf-8")):
            status, headers, body = self.request(prefix + name)
            self.assertEqual(200, status)
            self.assertEqual(mime, headers["Content-Type"])
            self.assertTrue(body)
            self.assertIn("default-src 'self'", headers["Content-Security-Policy"])
            self.assertIn("font-src 'self'", headers["Content-Security-Policy"])
            self.assertIn("style-src 'self' 'unsafe-inline'", headers["Content-Security-Policy"])
            if name.endswith(".woff2"):
                self.assertEqual(b"wOF2", body[:4])
        for font in (server.STATIC / "vendor/katex/fonts").glob("*.woff2"):
            self.assertEqual(200, self.request(prefix + "fonts/" + font.name)[0])
        html = self.request("/")[2]
        self.assertIn(b'/vendor/katex/katex.min.js', html)
        self.assertIn(b'/vendor/katex/katex.min.css', html)
        self.assertEqual(404, self.request(prefix + "fonts/KaTeX_Main-Regular.ttf")[0])
        self.assertEqual(404, self.request(prefix + "../app.js")[0])
        self.assertEqual(404, self.request(prefix + "fonts/missing.woff2")[0])

    def test_static_pwa(self):
        for name in ("","app.js","audio-worklet.js","styles.css","manifest.json","sw.js","icon.svg","icon-192.png","icon-512.png"):
            self.assertEqual(200,self.request("/"+name)[0],name)
        _, headers, body = self.request("/audio-worklet.js")
        self.assertEqual(headers["Content-Type"], "application/javascript; charset=utf-8")
        self.assertIn(b"registerProcessor", body)
        self.assertEqual(404,self.request("/server.py")[0])
        self.assertEqual(404,self.request("/media/references/%2e%2e")[0])


class Security(unittest.TestCase):
    def test_exchange_resumes_real_truncated_http_streams(self):
        data = bytes(range(250))*4000
        ranges, progress = [], []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                header = self.headers.get("Range")
                ranges.append(header)
                offset = int(header[6:-1]) if header else 0
                stop = (400000, 750000, len(data))[len(ranges)-1]
                self.send_response(206 if offset else 200)
                if offset:
                    self.send_header("Content-Range", f"bytes {offset}-{len(data)-1}/{len(data)}")
                self.send_header("Content-Length", str(len(data)-offset))
                self.end_headers()
                self.wfile.write(data[offset:stop])
                self.close_connection = True

        httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=httpd.serve_forever, daemon=True)
        thread.start()
        try:
            real_opener = server.urllib.request.build_opener(server.urllib.request.ProxyHandler({}))
            def open_local(request, timeout):
                return real_opener.open(server.urllib.request.Request(
                    f"http://127.0.0.1:{httpd.server_port}/artifact",
                    headers={"Range": request.get_header("Range")} if request.has_header("Range") else {}),
                    timeout=timeout)
            with tempfile.TemporaryDirectory() as home, patch("server.urllib.request.build_opener") as opener:
                opener.return_value.open.side_effect = open_local
                dest = Path(home)/"artifact.part"
                options = dict(destination=dest, resume=True, on_download=lambda done,total: progress.append((done,total)))
                for expected in (400000, 750000):
                    with self.assertRaises(server.Error):
                        server.exchange("https://example.test", "GET", "", **options)
                    self.assertEqual(data[:expected], dest.read_bytes())
                self.assertEqual(len(data), server.exchange("https://example.test", "GET", "", **options))
                self.assertEqual(data, dest.read_bytes())
            self.assertEqual([None, "bytes=400000-", "bytes=750000-"], ranges)
            self.assertEqual(sorted(progress), progress)
            self.assertTrue(all(total == len(data) for _, total in progress))
        finally:
            httpd.shutdown()
            httpd.server_close()
            thread.join()

    def test_exchange_range_ignored_restarts_and_invalid_range_does_not_append(self):
        import io
        class Response(io.BytesIO):
            status = 200
        with tempfile.TemporaryDirectory() as home, patch("server.urllib.request.build_opener") as opener:
            dest = Path(home)/"artifact.part"
            dest.write_bytes(b"old")
            def open_request(request, timeout):
                self.assertEqual("bytes=3-", request.get_header("Range"))
                response = Response(VIDEO)
                response.headers = {"Content-Length":str(len(VIDEO))}
                return response
            opener.return_value.open.side_effect = open_request
            self.assertEqual(len(VIDEO), server.exchange("https://example.test", "GET", "", destination=dest, resume=True))
            self.assertEqual(VIDEO, dest.read_bytes())
            for content_range, length in (("bytes 2-9/10", "8"), ("bytes 3-9/9", "7"),
                                          ("bytes 3-9/*", "7"), ("bytes 3-9/10", "6")):
                dest.write_bytes(b"old")
                response = Response(b"1234567")
                response.status = 206
                response.headers = {"Content-Range":content_range, "Content-Length":length}
                opener.return_value.open.side_effect = None
                opener.return_value.open.return_value = response
                with self.assertRaises(server.Error):
                    server.exchange("https://example.test", "GET", "", destination=dest, resume=True)
                self.assertEqual(b"old", dest.read_bytes())

    def test_resume_artifact_restarts_once_on_range_unsatisfiable(self):
        with tempfile.TemporaryDirectory() as home, patch.object(server, "DOWNLOAD_RETRY_DELAY", 0):
            calls = []
            def transfer(url, method, credential, destination, **kwargs):
                calls.append(destination.stat().st_size)
                if len(calls) == 1:
                    raise server.Error("range", upstream_status=416)
                destination.write_bytes(VIDEO)
                return len(VIDEO)
            store = server.Store(home, transport=transfer)
            part = Path(home)/"artifact.part"
            part.write_bytes(VIDEO[:4])
            self.assertEqual(len(VIDEO), store.resume_artifact("https://example.test", "", part,
                len(VIDEO), server.MAX_ARTIFACT, lambda done,total: None))
            self.assertEqual([4,0], calls)
            self.assertEqual(VIDEO, part.read_bytes())

    def test_resume_segment_progress_and_attempt_budget(self):
        data = bytes(range(100))
        with tempfile.TemporaryDirectory() as home, patch.object(server, "DOWNLOAD_RETRY_DELAY", 0):
            part = Path(home)/"artifact.part"
            calls, progress = [], []
            def segments(url, method, credential, destination, on_download, **kwargs):
                offset = destination.stat().st_size if destination.exists() else 0
                calls.append(offset)
                end = min(offset + 5, len(data))
                with destination.open("ab") as out:
                    out.write(data[offset:end])
                on_download(end, len(data))
                if end < len(data):
                    raise OSError("dropped")
                return end
            store = server.Store(home, transport=segments)
            self.assertEqual(len(data), store.resume_artifact("https://example.test", "", part,
                len(data), server.MAX_ARTIFACT, lambda done,total: progress.append(done)))
            self.assertEqual(list(range(0,100,5)), calls)
            self.assertEqual(sorted(progress), progress)
            self.assertEqual(data, part.read_bytes())

            calls.clear()
            part.unlink()
            data = bytes(range(150))
            with self.assertRaises(OSError):
                store.resume_artifact("https://example.test", "", part,
                    len(data), server.MAX_ARTIFACT, lambda done,total: None)
            self.assertEqual(24, len(calls))
            self.assertEqual(data[:120], part.read_bytes())

    def test_https_and_job_prefix(self):
        base="https://example.test/services/codex-task"
        for invalid in ("http://example.test","https://user@example.test","https://example.test/x/../y",
                        "https://example.test/x%2fy","https://example.test/x?q=1","https://example.test/x//y"):
            with self.subTest(invalid=invalid),self.assertRaises(server.Error):
                server.safe_base(invalid)
        for valid in ("/v1/jobs/j","v1/jobs/j",base+"/v1/jobs/j"):
            self.assertEqual(base+"/v1/jobs/j",server.service_link(base,valid))
        for invalid in ("https://evil.test/v1/jobs/j","http://example.test/services/codex-task/v1/jobs/j",
                        "https://example.test:444/services/codex-task/v1/jobs/j","/v1/jobs/../secret",
                        "/v1/jobs/%2e%2e/secret","/v1/jobs/j?key=x","/v1/jobs/j#fragment","/v1/jobs//j",
                        "https://example.test/other/v1/jobs/j","/v1/jobs/abc\\def"):
            with self.subTest(invalid=invalid),self.assertRaises(server.Error):
                server.service_link(base,invalid)
        self.assertIsNone(server.NoRedirect().redirect_request(None,None,302,None,None,None))
        with self.assertRaises(server.Error):
            server.exchange("http://example.test","GET","fixture")
        with self.assertRaises(server.Error):
            server.make_server(".",0,host="0.0.0.0")

    def test_exchange_streaming_callbacks_and_fixed_length(self):
        import io
        payload = {"text": "a"*150000}
        data = server.pack_json(payload)
        uploads, downloads = [], []
        class Response(io.BytesIO):
            status = 202
        with patch("server.urllib.request.build_opener") as opener:
            def open_request(request, timeout):
                self.assertEqual(str(len(data)), request.get_header("Content-length"))
                chunks = []
                while chunk := request.data.read(65536):
                    chunks.append(chunk)
                self.assertEqual(data,b"".join(chunks))
                response = Response(b'{}')
                response.headers = {"Content-Length":"2"}
                return response
            opener.return_value.open.side_effect = open_request
            server.exchange("https://example.test", "POST", "fixture", payload, expected=202,
                            on_upload=lambda done,total: uploads.append((done,total)))
        self.assertEqual([(0,len(data)),(65536,len(data)),(131072,len(data)),(len(data),len(data))], uploads)
        with tempfile.TemporaryDirectory() as home, patch("server.urllib.request.build_opener") as opener:
            response = Response(data)
            response.status = 200
            response.headers = {"Content-Length":str(len(data))}
            opener.return_value.open.return_value = response
            dest = Path(home)/"artifact.part"
            self.assertEqual(len(data),server.exchange("https://example.test","GET","fixture",destination=dest,
                on_download=lambda done,total: downloads.append((done,total))))
            self.assertEqual(data,dest.read_bytes())
        self.assertEqual(uploads,downloads)

    def test_explicit_studio_http_failure_is_allowlisted(self):
        import io
        for code, message in server.STUDIO_ERRORS.items():
            error = urllib.error.HTTPError("https://example.test",422,"bad",{},
                io.BytesIO(json.dumps({"error":{"code":code,"message":"PRIVATE"}}).encode()))
            with patch("server.urllib.request.build_opener") as opener:
                opener.return_value.open.side_effect=error
                with self.assertRaises(server.Error) as ctx:
                    server.exchange("https://example.test","POST","fixture",{})
            self.assertEqual(server.http_error_message(422, code),str(ctx.exception))

    def test_http_statuses_and_nested_safe_error_codes(self):
        import io
        for status, expected in server.ERRORS.items():
            for body, code in (
                ({"error":{"code":"FUTURE_CODE","message":"PRIVATE"}}, "FUTURE_CODE"),
                ({"errorCode":"PRIVATE_FIXTURE","code":"https://private.test"}, ""),
                ({"result":{"errorCode":"L"+"20_BAD"}}, ""),
                ({"error":{"message":"Traceback: /private/path"}}, ""),
            ):
                with self.subTest(status=status, body=body):
                    error = urllib.error.HTTPError("https://example.test",status,"bad",{},
                        io.BytesIO(json.dumps(body).encode()))
                    with patch("server.urllib.request.build_opener") as opener:
                        opener.return_value.open.side_effect=error
                        with self.assertRaises(server.Error) as ctx:
                            server.exchange("https://example.test","GET","PRIVATE_FIXTURE")
                    self.assertEqual(status, ctx.exception.upstream_status)
                    self.assertEqual(code, ctx.exception.code)
                    self.assertIn(expected, str(ctx.exception))
                    self.assertIn(f"HTTP {status}", str(ctx.exception))
                    if code:
                        self.assertIn(f"（错误码：{code}）", str(ctx.exception))
                    self.assertNotRegex(str(ctx.exception), r"PRIVATE|https://|Traceback|/private")

    def test_android_catalog_and_http_mapping_match_desktop(self):
        import re
        java = Path(__file__).resolve().parents[1] / "app/src/main/java/com/wayne/prismtask"
        media = (java/"MediaProtocol.java").read_text()
        media = media[media.index("static String describeError(String code, String fallback)"):]
        entries = {code: message for cases, message in re.findall(r'case (.*?) -> "(.*?)";', media)
                   for code in re.findall(r'"([A-Z0-9_]+)"', cases)}
        self.assertEqual(server.ERROR_CATALOG, entries)
        api = (java/"Api.java").read_text()
        entries = {int(status): message for status, message in re.findall(r'case (\d+) -> "(.*?)";', api)}
        self.assertEqual(server.ERRORS, entries)

    def test_raw_error_never_exposed(self):
        import io
        raw=io.BytesIO(b"secret-response-body")
        error=urllib.error.HTTPError("https://example.test",403,"forbidden",{},raw)
        with patch("server.urllib.request.build_opener") as opener:
            opener.return_value.open.side_effect=error
            with self.assertRaises(server.Error) as ctx:
                server.exchange("https://example.test","GET","private-key")
        self.assertNotIn("secret-response-body",str(ctx.exception))
        self.assertNotIn("private-key",str(ctx.exception))

    def test_forbidden_ui_label(self):
        root=Path(__file__).parent
        forbidden=("L"+"20").encode().lower()
        for p in root.rglob("*"):
            if p.is_file() and not {"__pycache__", "runtime"}.intersection(p.parts):
                data=p.read_bytes().lower()
                # The official KaTeX bundle contains an SVG path command, not a host label.
                if p == root / "static/vendor/katex/katex.min.js":
                    data=data.replace(forbidden+b"-12c116 12 171 0 207", b"svg-path")
                self.assertNotIn(forbidden,data,str(p))


if __name__ == "__main__":
    unittest.main()
