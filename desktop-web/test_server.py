"""Local HTTP integration tests using simulated HTTPS gateways."""
import base64
import http.client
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

    def __call__(self, url, method, token, body=None, expected=200, limit=8*server.MIB, destination=None, on_upload=None, on_download=None):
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

    def codex(self, mode="image", **extra):
        return self.api("codex/submit", {"mode":mode,"prompt":"画一个棱镜","model":"model-id",
                        "effort":"high","size":"1024x1536","quality":"high",
                        "images":[{"name":"ref.png","mimeType":"image/png","dataBase64":b64(PNG)}], **extra})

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
            self.assertEqual(message,self.api("jobs/"+job["localId"]+"/poll", {})["errorMessage"])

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
        self.assertEqual(len(AUDIO), self.api("state")["storageBytes"])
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
        self.assertEqual(len(b"new audio"), after["storageBytes"])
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
            self.assertEqual(message,str(ctx.exception))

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
