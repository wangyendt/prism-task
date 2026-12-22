#!/usr/bin/env python3
"""Prism Task desktop: loopback-only, standard-library service bridge."""
import argparse
import base64
import binascii
import copy
import json
import io
import http.client
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from local_asr import AUDIO_FORMATS, AsrError, LocalAsrManager, StreamingSessionManager
from local_polish import LocalPolishManager

MIB = 1024 * 1024
MAX_BODY = 128 * MIB
MAX_ARTIFACT = 512 * MIB
DIRECTOR_MAX_SHOTS = 120
DIRECTOR_MAX_FRAMES = 14400
MAX_BINARY = 92 * MIB
MAX_TRIM_VIDEO = 90 * MIB
STUDIO_SECONDS = 300
STUDIO_FRAMES = 9000
HERE = Path(__file__).resolve().parent
STATIC = (Path(getattr(sys, "_MEIPASS", HERE)) if getattr(sys, "frozen", False) else HERE) / "static"
DEFAULTS = dict(codexBase="https://wangye.xin/services/codex-task",
                mediaBase="https://wangye.xin/services/media", llmBase="",
                llmReuseMedia=True, keepAllJobs=False,
                codexToken="", mediaToken="", studioToken="", llmToken="")
TOKENS = ("codexToken", "mediaToken", "studioToken", "llmToken")
TERMINAL = {"completed", "failed", "cancelled", "needs_input"}
STATUS = TERMINAL | {"queued", "running", "upscaling"}
ID = re.compile(r"[A-Za-z0-9_-]{1,100}\Z")
NAME = re.compile(r"[A-Za-z0-9_.-]+\Z")
MODES = {"restore", "alternate", "fast"}
# Legacy history saved the UI label rather than the gateway capability.
# Keep these labels and slot requirements in sync with static/app.js.
LEGACY_MEDIA_TASKS = {
    "语音识别 (ASR)": "asr", "语音合成 (TTS)": "tts", "文生图": "text_to_image",
    "图生图": "image_to_image", "双图分镜": "multi_image", "文生视频": "text_to_video",
    "单图生视频": "image_to_video", "首尾帧": "first_last", "多图生视频": "reference_video",
    "视频续写": "extend_video", "动作迁移": "motion_transfer", "图片超分": "image_upscale",
    "视频超分": "video_upscale", "深度图": "depth", "姿态图": "pose", "物体分割": "segment",
}
LEGACY_VIDEO_TASKS = {"text_to_video", "image_to_video", "first_last", "reference_video",
                      "extend_video", "motion_transfer"}
LEGACY_GENERATION_TASKS = LEGACY_VIDEO_TASKS | {"text_to_image", "image_to_image", "multi_image"}
LEGACY_REQUIRED_SLOTS = {
    "asr": {"audio"}, "image_to_image": {"image"}, "image_to_video": {"image"},
    "image_upscale": {"image"}, "depth": {"image"}, "pose": {"image"}, "segment": {"image"},
    "first_last": {"first", "last"}, "multi_image": {"actor", "partner"}, "extend_video": {"video"},
    "video_upscale": {"video"}, "motion_transfer": {"actor", "video"},
}
RETRY_UNAVAILABLE = "原任务的输入素材已不可用，请前往创作页重新选择后提交"
DOWNLOAD_EXPIRED = "服务端缓存已过期，无法重新下载，请点击重试重新生成"
DOWNLOAD_RETRY_DELAY = 1.5
MIME_EXT = {
    "image/jpeg": ".jpg", "image/png": ".png", "image/webp": ".webp",
    "image/gif": ".gif", "audio/wav": ".wav", "audio/x-wav": ".wav",
    "audio/mpeg": ".mp3", "audio/mp3": ".mp3", "audio/flac": ".flac",
    "audio/mp4": ".m4a", "audio/m4a": ".m4a", "audio/x-m4a": ".m4a",
    "audio/aac": ".aac", "audio/ogg": ".ogg", "audio/amr": ".amr",
    "audio/webm": ".webm", "video/mp4": ".mp4", "video/webm": ".webm",
    "video/quicktime": ".mov",
}
ERRORS = {
    400: "请求参数校验未通过，请检查所选模型、帧数、尺寸、提示词与必填素材",
    401: "凭证无效或已过期，请前往连接设置更新对应服务的 Token",
    403: "凭证权限不匹配（请检查媒体、高级视频工坊或语言模型各自对应的凭证）",
    404: "服务端任务或产物不存在（可能已过期被清理），请重新提交任务",
    408: "服务请求超时，请缩短内容或减小素材，稍后重新查询",
    410: "服务端任务或产物已过期，请重新提交任务",
    413: "上传请求体过大，请压缩/裁剪视频或减少参考图片数量后重试",
    422: "请求参数校验未通过，请检查所选模型、帧数、尺寸、提示词与必填素材",
    429: "触发上游频率或额度限制，请稍候再试",
    500: "服务端内部处理异常，请稍后重试或切换其他模型",
    502: "网关未收到上游有效响应，请检查服务状态，稍后重新查询或重试",
    503: "服务端或上游模型服务暂不可用，请稍后重试",
    504: "网关等待上游响应超时，请缩短任务内容或稍后重新查询，避免重复提交",
}
STUDIO_ERRORS = {
    "REF_NO_FACE": "参考图未检测到清晰人脸，请更换正面清晰单人照",
    "REF_MULTIPLE_FACES": "参考图检测到多张人脸，请使用单人参考照",
    "REF_OVERSIZE": "参考图分辨率超过 800 万像素上限，请压缩后重试",
    "VIDEO_NO_FACE": "视频中未检测到可用人脸，请检查源视频画面",
    "VIDEO_LIMIT": "视频超过允许的分辨率、帧数或时长限制，请先裁剪压缩",
    "OUTPUT_LIMIT": "成片体积超过网关上限，请缩短时长或关闭超清后重试",
}
EXTRACT_ERRORS = {
    "EXTRACT_CHALLENGE_OR_BLOCKED": "抖音限制了无登录自动提取（需要登录或验证），请先在抖音保存视频后直接导入",
    "EXTRACT_UNSUPPORTED_URL": "链接格式不支持，请粘贴公开的抖音视频分享链接",
    "EXTRACT_TOO_LARGE": "该视频超过 48 MiB 提取上限，请先保存到本地裁剪后导入",
    "EXTRACT_TIMEOUT": "视频提取超时，请稍后重试或直接导入本地视频",
    "EXTRACT_TOOL_MISSING": "服务端视频提取环境暂不可用，请直接导入本地视频",
    "EXTRACT_RAM_UNAVAILABLE": "服务端视频提取环境暂不可用，请直接导入本地视频",
    "EXTRACT_FAILED": "视频提取失败，请检查链接是否有效或直接导入本地视频",
}
EXTRACT_LIMIT = 48 * MIB
INLINE_EXTRACT_TTL = 600


# Keep the catalog and HTTP messages in sync with MediaProtocol.java / Api.java.
ERROR_CATALOG = {
    **STUDIO_ERRORS, **EXTRACT_ERRORS,
    **dict.fromkeys("EMPTY DIRECT_EMPTY_TEXT".split(), "模型未返回有效正文（常见原因：开启深度思考后思考过程耗尽了生成长度 max_tokens，或触发安全/格式截断；建议换用 abliterix / 397b 模型、调大生成长度，或关闭深度思考后重试）"),
    **dict.fromkeys("CONTEXT_LENGTH_EXCEEDED PROMPT_TOO_LONG MAX_TOKENS_EXCEEDED".split(), "提示词或上下文超过模型长度上限，请精简内容、减少镜头数或分段生成"),
    **dict.fromkeys("CONTENT_POLICY SAFETY_BLOCKED MODERATION_BLOCKED".split(), "请求内容触发模型安全或内容策略限制，请调整表述或改用本地模型重试"),
    **dict.fromkeys("BUSY".split(), "服务端资源繁忙（可能已有其他任务占满 GPU 算力或触发并发/频率限制），请等待当前运行中的任务结束后重试"),
    **dict.fromkeys("JOB_BUFFER_FULL QUEUE_FULL".split(), "服务端任务队列已满，请等待已有任务完成后再提交"),
    **dict.fromkeys("RATE_LIMITED DIRECT_RATE_LIMITED".split(), "触发上游频率或额度限制，请稍候再试"),
    **dict.fromkeys("OUT_OF_MEMORY OOM CUDA_OOM GPU_OOM INSUFFICIENT_GPUS NO_GPU".split(), "服务端显存或可用 GPU 卡数不足，请等待其他任务释放显存、降低分辨率/时长或改用更小模型重试"),
    **dict.fromkeys("NOT_READY IMAGE_NOT_READY".split(), "所选模型尚未就绪（可能正在下载或加载权重），请刷新模型状态或稍后重试"),
    **dict.fromkeys("STARTUP_TIMEOUT".split(), "模型启动加载超时（大模型首次冷启动耗时较长），请稍后重试或改选较小模型"),
    **dict.fromkeys("TIMED_OUT TIMEOUT DIRECT_TIMEOUT".split(), "任务处理超时，请缩短视频时长/镜头数、减小输入素材或关闭深度思考后重试"),
    **dict.fromkeys("MODEL_UNAVAILABLE UNSUPPORTED_MODEL DIRECT_UNSUPPORTED_MODEL".split(), "所选模型当前不可用或不受上游支持，请刷新模型目录或切换其他模型"),
    **dict.fromkeys("UNSUPPORTED_REASONING_EFFORT DIRECT_UNSUPPORTED_REASONING".split(), "所选模型不支持当前思考等级，请改回服务默认或更换其他等级"),
    **dict.fromkeys("DIRECT_UNSUPPORTED_IMAGE_MODEL DIRECT_UNSUPPORTED_IMAGE_COMBINATION".split(), "当前主模型、思考等级或生图参数组合不受上游支持，请调整组合后重试"),
    **dict.fromkeys("DIRECT_EMPTY_IMAGE".split(), "上游生图请求未返回图片（可能触发版权 IP 或内容限制，建议改用「本地图像模型」或去掉版权 IP 原名后重试）"),
    **dict.fromkeys("TASK_DISABLED DISABLED".split(), "该任务能力当前在服务端已停用，请选择其他功能"),
    **dict.fromkeys("SERVICE_UNAVAILABLE UPSTREAM_UNAVAILABLE".split(), "服务端或上游模型服务暂不可用，请稍后重试"),
    **dict.fromkeys("UNAUTHORIZED AUTH_ERROR".split(), "凭证无效或已过期，请前往连接设置更新对应服务的 Token"),
    **dict.fromkeys("WRONG_CREDENTIAL FORBIDDEN".split(), "凭证权限不匹配（请检查媒体、高级视频工坊或语言模型各自对应的凭证）"),
    **dict.fromkeys("JOB_NOT_FOUND ARTIFACT_NOT_FOUND NOT_FOUND".split(), "服务端任务或产物不存在（可能已过期被清理），请重新提交任务"),
    **dict.fromkeys("BODY_TOO_LARGE".split(), "上传请求体过大，请压缩/裁剪视频或减少参考图片数量后重试"),
    **dict.fromkeys("INVALID_JOB INVALID_KIND INVALID_BODY INVALID_JSON REJECTED BAD_REQUEST VALIDATION_ERROR".split(), "请求参数校验未通过，请检查所选模型、帧数、尺寸、提示词与必填素材"),
    **dict.fromkeys("INVALID_TEXT INVALID_URL UNSUPPORTED_URL NO_URL".split(), "分享链接无效或不受支持，请重新复制公开视频分享链接"),
    **dict.fromkeys("ASSET_ERROR INVALID_MEDIA DECODE_ERROR".split(), "输入素材读取或解码失败，请检查文件是否损坏并转换为标准 JPG/PNG/MP4/WAV 格式"),
    **dict.fromkeys("SPEECH_UNAVAILABLE".split(), "语音识别或语音合成服务暂不可用，请稍后重试或切换离线语音"),
    **dict.fromkeys("SEGMENT_FAILED".split(), "多镜头分段视频生成失败，请检查分镜帧数/提示词或减少单次镜头数后重试"),
    **dict.fromkeys("POST_FAILED UPSCALE_FAILED".split(), "视频/图像后期处理或超清增强失败，可尝试关闭自动超清或切换增强模型后重试"),
    **dict.fromkeys("WORKER_ERROR INFERENCE_ERROR INTERNAL_ERROR".split(), "服务端模型推理执行异常，请稍后重试或切换其他模型"),
    **dict.fromkeys("CANCELLED".split(), "任务已取消"),
    **dict.fromkeys("DIRECT_AUTH_FAILED AUTH_NOT_FOUND AUTH_INVALID AUTH_EXPIRED AUTH_REFRESH_FAILED".split(), "服务器的 Codex 登录已失效或没有访问权限，请更新服务器登录；不代表组合不支持。"),
    **dict.fromkeys("DIRECT_SERVER_ERROR".split(), "OpenAI 上游暂时异常，请稍后重试，已保留原选择。"),
    **dict.fromkeys("DIRECT_TRANSPORT_ERROR".split(), "连接上游中断或超时，请稍后手动重试；不会自动换模型。"),
    **dict.fromkeys("DIRECT_UPSTREAM_BLOCKED".split(), "上游入口拒绝了连接，请检查服务器网络和访问状态；不代表组合不支持。"),
    **dict.fromkeys("DIRECT_REQUEST_REJECTED DIRECT_HTTP_ERROR USAGE_ERROR".split(), "服务或上游拒绝了请求参数，请检查图片尺寸、质量及输入内容；未确认是模型组合问题。"),
}


def safe_error_code(value, *secrets):
    return (value if isinstance(value, str) and re.fullmatch(r"[A-Z0-9_]{1,64}", value)
            and ("L" + "20") not in value
            and not any(secret and secret in value for secret in secrets) else "")


def response_error_code(response, *secrets):
    raw = response.get("result") if isinstance(response.get("result"), dict) else {}
    error = raw.get("error") if isinstance(raw.get("error"), dict) else {}
    outer = response.get("error") if isinstance(response.get("error"), dict) else {}
    return next((code for value in (raw.get("errorCode"), error.get("code"), raw.get("code"),
                                   response.get("errorCode"), outer.get("code"), response.get("code"))
                 if (code := safe_error_code(value, *secrets))), "")


def extract_error_code(response, default="EXTRACT_FAILED", *secrets):
    return response_error_code(response, *secrets) or default


def describe_error(code, fallback="任务处理失败，请检查素材或稍后重试"):
    return ERROR_CATALOG.get(code, fallback)


def with_error_code(message, code):
    if not safe_error_code(code):
        return message
    suffix = f"（错误码：{code}）"
    return message if suffix in message else message + suffix


def http_error_message(status, code=""):
    fallback = ERRORS.get(status, "服务请求失败，请检查连接后重试")
    return with_error_code(describe_error(code, fallback) + f"（HTTP {status}）", code)

# Only explanatory text is allowed, never diagnostics. Keep the human-readable
# prefix before a credential, path or stack marker, and discard the rest.
UNSAFE_DETAIL = re.compile(
    r"(?i)(?:\b(?:bearer|authorization|(?:access[_ -]?|refresh[_ -]?)token|api[_ -]?key|"
    r"password|credential|secret|cookie|traceback|stack\s*trace|exception)\b|"
    r"(?:token|password|secret|key|credential|cookie)\s*[=:]|"
    r"\b(?:sk-|eyJ)[A-Za-z0-9_.-]+|[A-Za-z0-9_+=.-]{28,}|"
    r"\b[A-Za-z][A-Za-z0-9+.-]*://|[A-Za-z]:[\\/]|[\\/]|"
    r"\bFile\s+[\"']|\bat\s+[\w.$<>]+\s*\(|\b\w+(?:Error|Exception)\s*:|"
    r"\b[\w.-]+\.(?:py|java|js|ts|go|rs|cpp):?\d*|"
    r"[{}\[\]\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069])",
    re.ASCII)


def safe_error_detail(value):
    if not isinstance(value, str):
        return ""
    match = UNSAFE_DETAIL.search(value)
    host = re.search("L" + "20", value, re.IGNORECASE)
    if host and (not match or host.start() < match.start()):
        match = host
    if match:
        value = value[:match.start()]
    return " ".join(value.split())[:300].strip()

def sanitize_progress(raw, *secrets):
    """Only public progress metrics; never forward arbitrary upstream data."""
    if not isinstance(raw, dict):
        return None
    clean = {}
    for key in ("percent", "current", "total", "secondsDone", "secondsTotal", "step", "steps", "queuePosition"):
        value = raw.get(key)
        try:
            if type(value) in (int, float) and math.isfinite(value) and value >= 0 and (key != "percent" or value <= 100):
                clean[key] = value
        except OverflowError:
            pass
    for key in ("phase", "label", "unit"):
        value = raw.get(key)
        if isinstance(value, str):
            for secret in secrets:
                if secret:
                    value = value.replace(secret, "••••")
            value = safe_error_detail(value)
            if value and "<" not in value and ">" not in value:
                clean[key] = value
    if isinstance(raw.get("gpus"), list):
        gpus = []
        for gpu in raw["gpus"]:
            if type(gpu) in (int, float) and 0 <= gpu <= 2147483647 and int(gpu) == gpu and gpu not in gpus:
                gpus.append(int(gpu))
        if gpus:
            clean["gpus"] = gpus
    return clean or None


TRANSFERS = {"uploading", "downloading"}
STAGES = {
    "queued": "等待处理", "running": "正在处理", "generating": "正在处理",
    "inference": "正在处理", "media": "正在处理", "studio": "正在处理",
    "llm": "正在处理", "extract": "正在提取视频", "extracting": "正在提取视频",
    "upscaling": "正在提升画质", "upscale": "正在提升画质", "completed": "已完成",
    "done": "已完成", "failed": "处理失败", "cancelled": "已取消", "needs_input": "需要补充信息",
}


class Error(Exception):
    def __init__(self, message, status=400, code="", upstream_status=None):
        super().__init__(message)
        self.status = status
        self.code = code
        self.upstream_status = upstream_status


def download_status(exc):
    if isinstance(exc, urllib.error.HTTPError):
        return exc.code
    return getattr(exc, "upstream_status", None) or getattr(exc, "status", None)


def transient_download_error(exc):
    status = download_status(exc)
    if status is not None:
        return status in {502, 503, 504}
    return isinstance(exc, (OSError, http.client.HTTPException))


def require(condition, message="请求参数无效", status=400):
    if not condition:
        raise Error(message, status)


def catalog_limit(catalog, name, default):
    limits = (catalog or {}).get("limits")
    value = limits.get(name) if isinstance(limits, dict) else None
    return value if type(value) is int and value > 0 else default


def video_limits(catalog, studio_mode):
    if studio_mode == "wan_refine":
        return 20, 480, 2073600, 2048
    if studio_mode in {"swap", "refine", "upscale"}:
        return min(STUDIO_SECONDS, catalog_limit(catalog, "studio_max_seconds", STUDIO_SECONDS)), STUDIO_FRAMES, 2073600, 2048
    return 250/24, 250, 1250000, 2048


def resolve_ffmpeg(*, with_source=False):
    """Prefer an explicit executable, then PATH, then the wheel's static binary."""
    def executable(value):
        return bool(value and os.path.isfile(value) and os.access(value, os.X_OK))

    path = os.environ.get("FFMPEG_BIN")
    source = "system"
    if not executable(path):
        path = shutil.which("ffmpeg")
    if not executable(path):
        try:
            import imageio_ffmpeg
            path = imageio_ffmpeg.get_ffmpeg_exe()
            if executable(path):
                # Use the package-relative path: macOS bundles may symlink data
                # and executables into different physical app directories.
                bundled = Path(imageio_ffmpeg.__file__).absolute().parent / "binaries"
                source = "bundled" if Path(path).absolute().is_relative_to(bundled) else "system"
            else:
                path = None
        except (ImportError, OSError, RuntimeError, ValueError):
            path = None
    if not path:
        source = "none"
    else:
        path = str(Path(path).absolute())
    return (path, source) if with_source else path


def safe_base(value):
    try:
        require(isinstance(value, str))
        value = value.strip().rstrip("/")
        u = urllib.parse.urlsplit(value)
        require(u.scheme == "https" and u.hostname and not u.username and
                u.password is None and "@" not in u.netloc and not u.query and
                not u.fragment and "?" not in value and "#" not in value and
                not re.search(r"[\s\\%]", value) and "//" not in u.path and
                all(s not in {".", ".."} for s in u.path.split("/")))
        _ = u.port
        return value
    except (ValueError, Error):
        raise Error("请输入完整 HTTPS 服务地址，不含用户名、查询参数或片段") from None


def service_link(base, link):
    """Root-relative /v1 paths are relative to the configured service."""
    base = safe_base(base)
    try:
        require(isinstance(link, str) and link and
                not re.search(r"[\s\\%?#]", link))
        require(all(p not in {".", ".."} for p in urllib.parse.urlsplit(link).path.split("/")))
        if link.startswith(("/v1/", "v1/")):
            candidate = base + "/" + link.lstrip("/")
        else:
            candidate = urllib.parse.urljoin(base + "/", link)
        a, b = urllib.parse.urlsplit(base), urllib.parse.urlsplit(candidate)
        require((a.scheme, a.hostname, a.port) == (b.scheme, b.hostname, b.port)
                and b.username is None and b.password is None and not b.query
                and not b.fragment and "//" not in b.path
                and b.path.startswith(a.path + "/v1/jobs/"))
        return candidate
    except (ValueError, Error):
        raise Error("服务返回了不可信的下载或任务地址", 502) from None


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class ChunkedHTTPSHandler(urllib.request.HTTPSHandler):
    def https_open(self, req):
        return self.do_open(http.client.HTTPSConnection, req, context=self._context, blocksize=65536)


class _ProgressBytesIO(io.BytesIO):
    def __init__(self, data, on_progress):
        super().__init__(data)
        self.total = len(data)
        self.on_progress = on_progress

    def read(self, size=-1):
        chunk = super().read(65536 if size < 0 else min(size, 65536))
        if chunk:
            self.on_progress(self.tell(), self.total)
        return chunk


def exchange(url, method, token, body=None, expected=200, limit=8*MIB, destination=None,
             on_upload=None, on_download=None, resume=False):
    """Stream fixed-length request bodies and artifacts; never expose raw errors."""
    require(urllib.parse.urlsplit(url).scheme == "https", "仅允许 HTTPS 服务")
    data = None if body is None else pack_json(body)
    require(data is None or len(data) <= MAX_BODY, "上传内容过大", 413)
    headers = {"Accept": "application/json" if destination is None else "*/*",
               "Accept-Encoding": "identity", "Authorization": "Bearer " + token}
    if data is not None:
        headers["Content-Type"] = "application/json"
        headers["Content-Length"] = str(len(data))
        if on_upload is not None:
            on_upload(0, len(data))
            data = _ProgressBytesIO(data, on_upload)
    offset = 0
    if destination is not None and resume:
        offset = destination.stat().st_size if destination.exists() else 0
        require(offset <= limit, "产物超过大小限制", 502)
        if offset:
            headers["Range"] = f"bytes={offset}-"
    request = urllib.request.Request(url, data, headers, method=method)
    try:
        timeout = (15 if method == "GET" and urllib.parse.urlsplit(url).path.endswith("/v1/catalog")
                   else 180 if data is not None or destination is not None else 45)
        with urllib.request.build_opener(NoRedirect(), ChunkedHTTPSHandler()).open(request, timeout=timeout) as response:
            partial = destination is not None and resume and offset > 0 and response.status == 206
            require(partial or response.status == (200 if destination is not None and resume else expected),
                    "服务返回了异常状态", 502)
            length = response.headers.get("Content-Length")
            if destination is not None and limit == EXTRACT_LIMIT and length is not None and int(length) > limit:
                raise Error(EXTRACT_ERRORS["EXTRACT_TOO_LARGE"], 413, "EXTRACT_TOO_LARGE")
            require(length is None or 0 <= int(length) <= limit, "服务返回内容过大", 502)
            if destination is None:
                raw = response.read(limit+1)
                require(len(raw) <= limit, "服务返回内容过大", 502)
                require(length is None or len(raw) == int(length), "服务响应不完整", 502)
                result = json.loads(raw)
                require(isinstance(result, dict), "服务响应格式无效", 502)
                return result
            total = offset if partial else 0
            expected_total = int(length) if length is not None else None
            segment_end = expected_total
            if partial:
                match = re.fullmatch(r"bytes (\d+)-(\d+)/(\d+)", response.headers.get("Content-Range", ""), re.ASCII)
                require(match is not None, "产物范围无效", 502)
                start, end, expected_total = map(int, match.groups())
                require(start == offset and end >= start and end < expected_total <= limit
                        and (length is None or int(length) == end-start+1), "产物范围无效", 502)
                segment_end = end+1
            with destination.open("ab" if partial else "wb") as out:
                if on_download:
                    on_download(total, expected_total or 0)

                def write_chunk(chunk):
                    nonlocal total
                    if limit == EXTRACT_LIMIT and total + len(chunk) > limit:
                        raise Error(EXTRACT_ERRORS["EXTRACT_TOO_LARGE"], 413, "EXTRACT_TOO_LARGE")
                    require(total + len(chunk) <= limit, "产物超过大小限制", 502)
                    require(segment_end is None or total + len(chunk) <= segment_end, "产物范围无效", 502)
                    out.write(chunk)
                    total += len(chunk)
                    if on_download:
                        on_download(total, expected_total or 0)

                # read1 avoids losing buffered bytes when a subsequent socket read fails.
                read = response.read1 if isinstance(response, http.client.HTTPResponse) else response.read
                try:
                    while chunk := read(65536):
                        write_chunk(chunk)
                except http.client.IncompleteRead as exc:
                    if exc.partial:
                        write_chunk(exc.partial)
                    raise Error("产物下载不完整", 502) from None
            require(total > 0 and (expected_total is None or total == expected_total),
                    "产物下载不完整", 502)
            return total
    except urllib.error.HTTPError as exc:
        error_code = ""
        try:
            data = exc.read(8193)
            raw = json.loads(data) if len(data) <= 8192 else None
            if isinstance(raw, dict):
                error_code = response_error_code(raw, token)
        except (OSError, http.client.HTTPException, ValueError, TypeError):
            pass
        finally:
            exc.close()
        raise Error(http_error_message(exc.code, error_code), 502, error_code, upstream_status=exc.code) from None
    except (OSError, http.client.HTTPException, ValueError, TypeError) as exc:
        if isinstance(exc, TimeoutError) or isinstance(getattr(exc, "reason", None), TimeoutError):
            raise Error(with_error_code(describe_error("TIMEOUT"), "TIMEOUT"), 502, "TIMEOUT") from None
        raise Error("服务连接或响应异常，请检查连接后重试", 502) from None


def atomic(path, data):
    fd, name = tempfile.mkstemp(dir=path.parent, prefix=".prism-", suffix=".part")
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(data)
            output.flush()
            os.fsync(output.fileno())
        os.replace(name, path)
        if os.name == "posix":
            path.chmod(0o600)
    finally:
        Path(name).unlink(missing_ok=True)


def read_json(path, default):
    if not path.exists():
        atomic(path, json.dumps(default, ensure_ascii=False).encode())
        return copy.deepcopy(default)
    with path.open(encoding="utf-8") as stream:
        return json.load(stream)


def decoded(data, mime, limit=None):
    require(mime in MIME_EXT and isinstance(data, str), "素材格式不支持")
    limit = limit or (20*MIB if mime.startswith("image/") else MAX_BINARY if mime.startswith("video/") else 48*MIB)
    require(len(data) <= 4*((limit+2)//3), "素材超过大小限制", 413)
    try:
        raw = base64.b64decode(data, validate=True)
    except (ValueError, binascii.Error):
        raise Error("素材编码无效") from None
    require(0 < len(raw) <= limit, "素材超过大小限制", 413)
    return raw


def media_name(name):
    require(isinstance(name, str) and NAME.fullmatch(name) and name not in {".", ".."},
            "文件名无效", 404)
    return name


def pack_json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()


def nonblank(value, message="请输入内容"):
    require(isinstance(value, str) and value.strip(), message)
    return value.strip()


def valid_dimensions(width, height):
    return (type(width) is int and type(height) is int and
            320 <= width <= 1536 and 320 <= height <= 1536 and
            width % 32 == height % 32 == 0 and width * height <= 1250000)


def valid_frames(frames, wan=False, replacement=False):
    return type(frames) is int and (
        41 <= frames <= (81 if replacement else 177) and (frames - 1) % 4 == 0 if wan
        else 39 <= frames <= 243 and (frames - 5) % 17 == 0)


def audio_mime(mime):
    return isinstance(mime, str) and mime in AUDIO_FORMATS and mime in MIME_EXT


def supports_h3_loras(capability, profile):
    if capability in ("text_to_video", "image_to_video", "first_last", "extend_video"):
        return profile in ("h3", "h3_eros")
    if capability == "reference_video":
        return profile in ("h3", "h3_eros", "depth")
    if capability == "motion_transfer":
        return profile == "tara"
    return capability == "director" and profile in ("h3md", "h3md_ref", "h3md_eros", "h3md_ref_eros")


def validate_media_job(kind, job, files):
    if "loras" in job:
        loras = job["loras"]
        require(kind == "media" and supports_h3_loras(job.get("capability"), job.get("profile")),
                "此任务不支持 H3 LoRA")
        require(isinstance(loras, list) and len(loras) <= 6, "最多挂载 6 个 H3 LoRA")
        names = set()
        for lora in loras:
            require(isinstance(lora, dict) and isinstance(lora.get("name"), str)
                    and lora["name"].strip() and lora["name"] not in names
                    and type(lora.get("strength")) in (int, float) and 0 <= lora["strength"] <= 2,
                    "H3 LoRA 名称须唯一，权重须为 0.0–2.0")
            names.add(lora["name"])
    require(job.get("task") != "audio.clone" or kind == "studio", "参考音色需要高级视频工坊凭证")
    if kind == "llm":
        require(job.get("max_tokens", 1024) in {512,1024,2048,4096,8192,16384}, "生成长度无效")
        require(isinstance(job.get("enable_thinking", False), bool), "推理设置无效")
        return
    if "width" in job or "height" in job:
        require(valid_dimensions(job.get("width"), job.get("height")), "画面尺寸不符合要求")
    if "frames" in job:
        wan = kind == "studio" or "wan" in str(job.get("profile", "")).lower()
        require(valid_frames(job["frames"], wan, kind == "studio"), "请检查帧数")
    if "active_frames" in job:
        require(type(job["active_frames"]) is int and 1 <= job["active_frames"] <= job.get("frames", 0),
                "有效动作帧数无效")
    if kind == "studio":
        if job.get("task") == "audio.clone":
            require(job.get("consent") is True, "请确认参考音色的使用授权")
            prompt = job.get("prompt")
            require(isinstance(prompt, str) and prompt.strip() and len(prompt) <= 500, "朗读文本须为 1–500 字")
            transcript = job.get("prompt_text", "")
            require(isinstance(transcript, str) and len(transcript) <= 1000, "参考音频原文最多 1000 字")
            require("seed" not in job or type(job["seed"]) is int, "随机种子无效")
            require(set(files) == {"audio"} and isinstance(files["audio"], dict)
                    and audio_mime(files["audio"].get("mime")), "请选择参考音频")
            return
        required = {"video"}
        if job["mode"] != "upscale":
            required.add("ref0")
        if job["mode"] == "wan_refine":
            required.add("actor")
            nonblank(job.get("prompt"), "请输入提示词")
            require("frames" in job, "请选择帧数")
        require(required <= files.keys(), "请添加视频与必需的参考素材")
        return
    capability = job.get("capability")
    if capability == "director":
        shots, characters = job.get("shots"), job.get("characters", [])
        require(isinstance(shots, list) and 1 <= len(shots) <= DIRECTOR_MAX_SHOTS and
                all(isinstance(s, dict) and valid_frames(s.get("frames")) and
                    isinstance(s.get("prompt"), str) and s["prompt"].strip() for s in shots) and
                sum(s["frames"] for s in shots) <= DIRECTOR_MAX_FRAMES, "请选择 1–120 个有效镜头，合计不超过 14,400 帧")
        require(isinstance(characters, list) and len(characters) <= 8, "最多八位参考角色")
        ids = set()
        for index, c in enumerate(characters):
            require(isinstance(c, dict) and isinstance(c.get("id"), str) and c["id"] and
                    c["id"] not in ids and isinstance(c.get("name"), str) and c["name"].strip() and
                    c.get("slot") == "ref"+str(index) and c["slot"] in files,
                    "每位角色需要唯一 ID、名称与参考图片")
            ids.add(c["id"])
        require(job.get("profile") in (("h3md_ref", "h3md_ref_eros") if characters else ("h3md", "h3md_eros")), "导演模型无效")
        for shot in shots:
            if "transition" in shot:
                transition = shot.get("transition")
                require(isinstance(transition, str) and transition in {"continue", "cut"},
                        "镜头切换类型（transition）须为 continue 或 cut")
            require(isinstance(shot.get("images", []), list) and
                    all(x in ids for x in shot.get("images", [])), "镜头包含未添加的角色")
    elif capability == "tts":
        require(len(nonblank(job.get("prompt"), "请输入朗读文本")) <= 500, "朗读文本最多 500 字")


class Store:
    def __init__(self, home, transport=exchange):
        self.home = Path(home).expanduser().resolve()
        self.home.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.lock = threading.RLock()
        self.download_lock = threading.Lock()
        self.transport = transport
        self.polling = set()
        self.inline_extracts = {}
        self.extract_dir = self.home / "tmp-extract"
        self.extract_dir.mkdir(mode=0o700, exist_ok=True)
        for path in self.extract_dir.glob("extract-*.mp4"):
            path.unlink(missing_ok=True)
        self.asr = LocalAsrManager(self.home, resolve_ffmpeg)
        self.streaming = StreamingSessionManager(self.home, self.asr)
        self.polish = LocalPolishManager(self.home)
        for directory in ("artifacts", "references", "characters", "voices", "library"):
            (self.home / directory).mkdir(mode=0o700, exist_ok=True)
        for part in (self.home / "artifacts").glob(".download-*.part"):
            part.unlink(missing_ok=True)
        self.config = {**DEFAULTS, **read_json(self.home / "config.json", DEFAULTS)}
        if os.name == "posix":
            (self.home / "config.json").chmod(0o600)
        self.jobs = read_json(self.home / "jobs.json", [])
        for job in self.jobs:
            # Progress is live, not a reliable snapshot across restarts.
            job.pop("progress", None)
            if job["status"] == "uploading":
                job.update(status="failed", stage="上传中断", errorMessage="上传已中断，请重试",
                           finished=int(time.time()*1000), transferBytes=0, transferTotal=0)
            elif job["status"] == "downloading":
                job.update(status="running", stage="等待恢复下载", transferBytes=0, transferTotal=0)
        # Preserve only parts belonging to resumable jobs across process restarts.
        resumable = {job["localId"] for job in self.jobs
                     if job["status"] not in {"completed", "cancelled"} and not job.get("downloadExpired")}
        for part in (self.home/"artifacts").glob(".resume-*.part"):
            match = re.fullmatch(r"\.resume-([a-f0-9]{32})-\d+\.part", part.name)
            if match and match[1] not in resumable:
                try:
                    part.unlink(missing_ok=True)
                except OSError:
                    pass
        self.characters = read_json(self.home / "characters.json", {"groups": [], "items": []})
        self.voices = read_json(self.home / "voices.json", [])
        self.library = read_json(self.home / "library.json",
                                 dict(version=1, migratedLegacy=False, folders=[], items=[]))
        self.migrate_legacy_library()
        self.catalogs = read_json(self.home / "catalogs.json",
                                  dict(codexCatalog=None, mediaCatalog=None, llmCatalog=None))
        self.catalog_refresh_epoch = {}
        self.trim()

    def save(self, name, value):
        atomic(self.home / (name + ".json"), pack_json(value))

    def scrub(self, value, key=False):
        # Redact credentials even if an upstream mistakenly includes them in a success response.
        if isinstance(value, str):
            for k in TOKENS:
                token = self.config.get(k)
                if token:
                    # Structural keys must survive short fixture credentials; free-form
                    # output is always redacted (including an echoed short credential).
                    if not key or len(token) >= 8 or value == token:
                        value = value.replace(token, "••••")
            return value
        if isinstance(value, list):
            return [self.scrub(v) for v in value]
        if isinstance(value, dict):
            return {self.scrub(k, key=True): self.scrub(v) for k, v in value.items()
                    if k.casefold() not in {"token", "authorization", *(t.casefold() for t in TOKENS)}}
        return value

    def credentials(self, slot):
        c = self.config
        if slot == "llm" and c["llmReuseMedia"]:
            base, token = c["mediaBase"], c["mediaToken"]
        else:
            base = c["mediaBase"] if slot == "studio" else c[slot+"Base"]
            token = c[slot+"Token"]
        require(bool(base and token), "请先在连接页配置服务地址和密钥")
        return safe_base(base), token

    def state(self):
        config = {k: self.config[k] for k in DEFAULTS if k not in TOKENS}
        config.update({"has"+k[0].upper()+k[1:]: bool(self.config[k]) for k in TOKENS})
        size = sum(p.stat().st_size for d in ("artifacts", "references", "characters", "voices", "library")
                   for p in (self.home/d).iterdir() if p.is_file())
        ffmpeg, source = resolve_ffmpeg(with_source=True)
        characters = dict(self.characters, items=[
            dict(item, available=(self.home/"characters"/item["filename"]).is_file()
                 and not (self.home/"characters"/item["filename"]).is_symlink())
            for item in self.characters["items"]])
        return self.scrub(dict(config=config, jobs=[self.public_job(j) for j in self.jobs], characters=characters, voices=self.voices,
                               library=self.public_library(),
                               storageBytes=size, ffmpegAvailable=bool(ffmpeg), ffmpegSource=source,
                               asr=self.asr_status(), polish=self.polish.status(), **self.catalogs))

    def refresh(self, slot, force=False):
        with self.lock:
            base, token = self.credentials(slot)
            epoch = self.catalog_refresh_epoch.get(slot, 0) + 1
            self.catalog_refresh_epoch[slot] = epoch
        route = {"codex": "v1/models" + ("?refresh=true" if force else ""),
                 "media": "v1/catalog", "llm": "v1/llm/models"}[slot]
        result = self.transport(base+"/"+route, "GET", token)
        if slot == "media":
            require(isinstance(result.get("routes"), dict) and isinstance(result.get("tasks"), dict),
                    "媒体目录格式无效", 502)
        else:
            require(isinstance(result.get("models"), list) and
                    all(isinstance(m, dict) and m.get("id") for m in result["models"]),
                    "模型目录格式无效", 502)
        with self.lock:
            # Never install a response fetched with a previous endpoint or credential.
            require(self.catalog_refresh_epoch[slot] == epoch and self.credentials(slot) == (base, token),
                    "目录刷新已被更新的请求或连接设置替代", 409)
            catalog = self.scrub(result)
            updated = dict(self.catalogs, **{slot+"Catalog": catalog})
            self.save("catalogs", updated)
            self.catalogs = updated
            return catalog

    def settings(self, slot, body):
        if slot == "storage":
            require(isinstance(body.get("keepAllJobs"), bool))
            self.config["keepAllJobs"] = body["keepAllJobs"]
            self.save("config", self.config)
            self.trim()
            return self.state()
        old = self.config
        new = dict(old)
        base_key, token_key = slot+"Base", slot+"Token"
        if base_key in body:
            new[base_key] = "" if slot == "llm" and body[base_key] == "" else safe_base(body[base_key])
        if slot == "llm" and "llmReuseMedia" in body:
            require(isinstance(body["llmReuseMedia"], bool))
            new["llmReuseMedia"] = body["llmReuseMedia"]
        changed = new[base_key] != old[base_key]
        for key in (token_key, "studioToken") if slot == "media" else (token_key,):
            supplied = body.get(key)
            if supplied is not None:
                require(isinstance(supplied, str) and not re.search(r"[\r\n]", supplied), "密钥格式无效")
                new[key] = supplied.strip()
            elif changed:
                # Never transmit credentials saved for a different service address.
                new[key] = ""
        if changed and slot == "codex":
            require(bool(new[token_key]), "更换服务地址时请输入对应密钥")
        if changed and slot == "media":
            require(bool(new[token_key]), "更换服务地址时请输入对应密钥")
        if changed and slot == "llm" and not new["llmReuseMedia"] and new[base_key]:
            require(bool(new[token_key]), "更换服务地址时请输入对应密钥")
        self.config = new
        self.save("config", new)
        if changed or (slot == "llm" and new["llmReuseMedia"] != old["llmReuseMedia"]):
            self.catalogs[slot+"Catalog"] = None
        if slot == "media" and changed and new["llmReuseMedia"]:
            self.catalogs["llmCatalog"] = None
        self.save("catalogs", self.catalogs)
        warning = ""
        for target in [slot] + (["llm"] if slot == "media" and new["llmReuseMedia"] else []):
            try:
                self.credentials(target)
            except Error:
                continue
            try:
                self.refresh(target)
            except Error as exc:
                warning = str(exc)
        return dict(self.state(), warning=warning)

    def find(self, local_id):
        job = next((j for j in self.jobs if j["localId"] == local_id), None)
        require(job is not None, "本地任务不存在", 404)
        return job

    def resume_path(self, job, index):
        return self.home/"artifacts"/f'.resume-{job["localId"]}-{index}.part'

    def clear_resume_parts(self, job):
        for part in (self.home/"artifacts").glob(f'.resume-{job["localId"]}-*.part'):
            try:
                part.unlink(missing_ok=True)
            except OSError:
                # Windows may still have an active download handle; its worker
                # repeats cleanup after closing the stream.
                pass

    def remove(self, job):
        self.clear_resume_parts(job)
        for directory in ("artifacts", "references"):
            for path in (self.home/directory).glob(job["localId"]+"-*"):
                path.unlink(missing_ok=True)
        self.jobs.remove(job)

    def trim(self):
        if not self.config["keepAllJobs"]:
            for job in self.jobs[30:]:
                if job["status"] not in TRANSFERS:
                    self.remove(job)
        self.save("jobs", self.jobs)

    def store_ref(self, local_id, index, name, mime, raw):
        filename = local_id+"-"+str(index)+MIME_EXT[mime]
        atomic(self.home/"references"/filename, raw)
        return dict(name=name, mime=mime, size=len(raw), filename=filename,
                    url="/media/references/"+filename)

    def replay_snapshot(self, value):
        """Persist no authentication fields, even in arbitrary nested job/workflow data."""
        if isinstance(value, dict):
            return {k: self.replay_snapshot(v) for k, v in value.items()
                    if re.sub(r"[^a-z0-9]", "", k.lower()) not in {
                        "token", "authorization", "credential", "credentials", "password",
                        "apikey", "secret", "secretkey", "clientsecret", "accesskey", "accesstoken", "refreshtoken", "bearertoken",
                        "codextoken", "mediatoken", "studiotoken", "llmtoken", "consent"}}
        if isinstance(value, list):
            return [self.replay_snapshot(v) for v in value]
        if isinstance(value, str):
            for k in TOKENS:
                token = self.config.get(k)
                if token and (len(token) >= 8 or value == token):
                    value = value.replace(token, "••••")
        return value

    def reference_available(self, ref):
        name = ref.get("filename")
        if not isinstance(name, str) or not NAME.fullmatch(name) or name in {".", ".."}:
            return False
        path = self.home/"references"/name
        return path.is_file() and not path.is_symlink()

    def legacy_retry_spec(self, job):
        """Reconstruct only the supported legacy requests from saved metadata and files.

        Old history lacks advanced parameters; use the creation form's defaults,
        never guess missing files or reuse a previous Studio consent.
        """
        refs = job.get("references", [])
        require(isinstance(refs, list) and all(self.reference_available(r) and r.get("mime") in MIME_EXT
                for r in refs), RETRY_UNAVAILABLE, 409)
        common = {k: job[k] for k in ("engineTag", "taskLabel", "promptPreview", "workflow", "workflowDraft") if k in job}
        kind, credential = job.get("kind"), job.get("credential")
        prompt, model = job.get("prompt"), job.get("model")
        def text(value):
            return isinstance(value, str) and bool(value.strip())

        if kind == "codex" or credential == "codex":
            mode = job.get("mode") or {"生图": "image", "识图": "vision", "生文": "text",
                                      "IP 角色生成": "image"}.get(job.get("taskLabel"), "vision" if refs else "text")
            require(text(prompt) and text(model) and mode in {"text", "image", "vision"} and
                    all(r["mime"].startswith("image/") and isinstance(r.get("name"), str) for r in refs) and
                    (mode != "vision" or refs), RETRY_UNAVAILABLE, 409)
            spec = dict(type="codex", mode=mode, prompt=prompt, model=model, references=refs, **common)
        elif kind == "extract":
            require(text(prompt) and not refs, RETRY_UNAVAILABLE, 409)
            spec = dict(type="extract", text=prompt, **common)
        elif kind == "llm" or credential == "llm":
            require(text(prompt) and text(model) and not refs, RETRY_UNAVAILABLE, 409)
            spec = dict(type="media", kind="llm", job=dict(profile=model, prompt=prompt, max_tokens=1024),
                        fileSlots={}, **common)
        else:
            slots = {r["name"]: r for r in refs}
            require(len(slots) == len(refs), RETRY_UNAVAILABLE, 409)
            upscale = job.get("upscale") or {}
            if kind == "studio" or credential == "studio":
                # Legacy Studio stored no mode. A video without photos is an upscale;
                # a video with consecutive reference photos is a V4 swap.
                required = {"video"} | {"ref"+str(i) for i in range(len(slots)-1)}
                require(1 <= len(slots) <= 6 and slots.keys() == required, RETRY_UNAVAILABLE, 409)
                mode = "swap" if len(slots) > 1 else "upscale"
                payload = dict(task="video.studio", mode=mode, algorithm="v4", variant="1a",
                               upscale=mode == "upscale" or bool(upscale.get("enabled")))
                kind = "studio"
            else:
                capability = LEGACY_MEDIA_TASKS.get(job.get("taskLabel"))
                require(kind == "media" and capability and text(model), RETRY_UNAVAILABLE, 409)
                required = LEGACY_REQUIRED_SLOTS.get(capability, set())
                allowed = required
                if capability == "reference_video":
                    required = {"actor", "partner", "scene", "depth"} if model == "depth" else {"ref0"}
                    allowed = required if model == "depth" else {"ref"+str(i) for i in range(6)}
                require(required <= slots.keys() <= allowed, RETRY_UNAVAILABLE, 409)
                payload = dict(capability=capability, profile=model)
                if capability in LEGACY_GENERATION_TASKS | {"tts", "segment"}:
                    require(text(prompt), RETRY_UNAVAILABLE, 409)
                    payload["prompt"] = prompt
                if capability in LEGACY_GENERATION_TASKS and not (capability == "image_to_image" and model in {"qwen", "zimage"}):
                    payload.update(width=832, height=480) if capability in LEGACY_VIDEO_TASKS else payload.update(width=1024, height=1024)
                if capability in LEGACY_VIDEO_TASKS:
                    payload["frames"] = 73
                require(not upscale.get("enabled") or upscale.get("mode") in MODES, RETRY_UNAVAILABLE, 409)
            require(all(r["mime"].startswith(("video/" if slot == "video" else "audio/" if slot == "audio" else "image/"))
                        for slot, r in slots.items()), RETRY_UNAVAILABLE, 409)
            validate_media_job(kind, payload, slots)
            spec = dict(type="media", kind=kind, job=payload, fileSlots=slots,
                        upscale=upscale if kind == "media" else {}, **common)
        return self.replay_snapshot(spec)

    def retry_files(self, job):
        spec = job.get("retry")
        if spec is None:
            spec = self.legacy_retry_spec(job)
        require(isinstance(spec, dict), "原任务的输入素材已不可用，请前往创作页重新选择后提交", 409)
        refs = spec["references"] if spec.get("type") == "codex" else list(spec["fileSlots"].values()) if spec.get("type") == "media" else []
        require(spec.get("type") in {"codex", "media", "extract"}, "原任务的输入素材已不可用，请前往创作页重新选择后提交", 409)
        names = {r["filename"] for r in job.get("references", [])}
        require({r.get("filename") for r in refs} == names, "原任务的输入素材已不可用，请前往创作页重新选择后提交", 409)
        for ref in refs:
            name = ref.get("filename")
            require(name in names and self.reference_available(ref),
                    "原任务的输入素材已不可用，请前往创作页重新选择后提交", 409)
        return spec

    def can_retry(self, job):
        if job.get("status") not in {"failed", "cancelled"}:
            return False
        try:
            self.retry_files(job)
            return True
        except (Error, TypeError, KeyError, AttributeError):
            return False

    def can_redownload(self, job):
        return (job.get("status") == "failed" and not job.get("downloadExpired")
                and (job.get("stage") == "下载失败" or job.get("downloadFailed") is True)
                and bool(job.get("statusUrl")))

    def public_job(self, job):
        result = dict(job.get("result") or {})
        code = result.get("errorCode") or job.get("errorCode")
        if job.get("kind") == "extract" and job.get("status") == "failed":
            code = extract_error_code(job, code, *(self.config.get(k) for k in TOKENS))
        mapped = dict(job)
        if job.get("status") == "failed":
            code = safe_error_code(code, *(self.config.get(k) for k in TOKENS))
            if code and not (job.get("downloadExpired") or self.can_redownload(job)):
                # Refresh historical descriptions without echoing raw stored diagnostic text.
                message = describe_error(code)
                if code not in EXTRACT_ERRORS:
                    message = with_error_code(message, code)
                    detail = safe_error_detail(self.scrub(result.get("errorDetail")))
                    if detail:
                        message += " · 上游说明：" + detail
                # HTTP errors already include the status-specific context.
                if result.get("httpStatus") in ERRORS:
                    message = http_error_message(result["httpStatus"], code)
                mapped.update(errorMessage=message, result=dict(result, errorCode=code, errorMessage=message))
            elif not code:
                had_code = result.pop("errorCode", None) or mapped.get("errorCode")
                mapped.pop("errorCode", None)
                if had_code and not job.get("downloadExpired"):
                    message = http_error_message(result["httpStatus"]) if result.get("httpStatus") in ERRORS else describe_error("")
                    result.pop("errorDetail", None)
                    result["errorMessage"] = mapped["errorMessage"] = message
                mapped["result"] = result
        return dict(mapped, canRetry=self.can_retry(job), canRedownload=self.can_redownload(job),
                    references=[dict(r, available=self.reference_available(r)) for r in job.get("references", [])],
                    draftReferences=[dict(r, available=self.reference_available(r)) for r in job.get("draftReferences", [])])

    def retry(self, job, body):
        require(job["status"] in {"failed", "cancelled"}, "仅可重试失败或已取消的任务", 409)
        require(self.can_retry(job), "原任务的输入素材已不可用，请前往创作页重新选择后提交", 409)
        spec = copy.deepcopy(self.retry_files(job))
        def data(ref):
            try:
                return base64.b64encode((self.home/"references"/ref["filename"]).read_bytes()).decode()
            except OSError:
                raise Error("原任务的输入素材已不可用，请前往创作页重新选择后提交", 409) from None
        # Draft images are optional composer materials, never required for exact replay.
        spec["draftFiles"] = {}
        for ref in job.get("draftReferences", []):
            if self.reference_available(ref):
                try:
                    spec["draftFiles"][ref["slot"]] = dict(mime=ref["mime"], data=data(ref))
                except Error:
                    # A removed optional draft image must not prevent replay.
                    pass
        if spec["type"] == "codex":
            spec["images"] = [dict(name=r["name"], mimeType=r["mime"], dataBase64=data(r)) for r in spec.pop("references")]
            return self.codex(spec)
        if spec["type"] == "media":
            if spec["kind"] == "studio":
                require(body.get("consentConfirmed") is True, "请确认所有人物及素材的使用授权", 409)
                spec["job"]["consent"] = True
            spec["files"] = {slot: dict(mime=r["mime"], data=data(r)) for slot, r in spec.pop("fileSlots").items()}
            return self.media(spec)
        return self.extract(spec)

    def submit(self, slot, kind, route, payload, refs, body, label):
        base, token = self.credentials(slot)
        local_id = uuid.uuid4().hex
        try:
            references = [self.store_ref(local_id, i, *ref) for i, ref in enumerate(refs)]
            total = len(pack_json(payload))
            require(total <= MAX_BODY, "上传内容过大", 413)
            job = dict(localId=local_id, kind=kind, credential=slot, base=base,
                       status="uploading", stage="正在上传素材", result={}, artifacts=[],
                       transferBytes=0, transferTotal=total,
                       references=references, created=int(time.time()*1000),
                       engineTag=body.get("engineTag") or ("codex" if slot == "codex" else "llm" if slot == "llm" else "media"),
                       taskLabel=body.get("taskLabel") or label,
                       promptPreview=str(body.get("promptPreview", payload.get("prompt", payload.get("job", {}).get("prompt", payload.get("text", "")))))[:600],
                       prompt=str(payload.get("prompt", payload.get("job", {}).get("prompt", payload.get("text", body.get("promptPreview", "")))))[:20000],
                       model=payload.get("model", payload.get("job", {}).get("profile", "")),
                       upscale=payload.get("upscale", {}), errorMessage="")
            # Optional client workflow continuation, persisted alongside the job.
            if isinstance(body.get("workflow"), dict):
                job["workflow"] = body["workflow"]
            if "workflowDraft" in body:
                require(isinstance(body["workflowDraft"], dict), "工作流草稿格式无效")
                job["workflowDraft"] = self.replay_snapshot(body["workflowDraft"])
            draft_files = body.get("draftFiles", {})
            require(isinstance(draft_files, dict) and len(draft_files) <= 8, "工作流参考图格式无效")
            draft_refs = []
            for i, (draft_slot, item) in enumerate(draft_files.items()):
                require(re.fullmatch(r"[A-Za-z0-9_]{1,64}", draft_slot) and isinstance(item, dict),
                        "工作流素材槽位无效")
                mime = item.get("mime")
                require(isinstance(mime, str) and mime.startswith("image/"), "请选择图片素材")
                raw = decoded(item.get("data"), mime, 20*MIB)
                signature = {
                    "image/png": raw.startswith(b"\x89PNG\r\n\x1a\n"),
                    "image/jpeg": raw.startswith(b"\xff\xd8\xff"),
                    "image/gif": raw.startswith((b"GIF87a", b"GIF89a")),
                    "image/webp": raw.startswith(b"RIFF") and raw[8:12] == b"WEBP",
                }
                require(signature.get(mime), "工作流素材不是有效的图片格式")
                draft_refs.append(dict(self.store_ref(local_id, "draft-"+str(i), draft_slot, mime, raw),
                                       slot=draft_slot))
            job["draftReferences"] = draft_refs
            common = {k: job[k] for k in ("engineTag", "taskLabel", "promptPreview", "workflow", "workflowDraft") if k in job}
            if kind == "codex":
                retry = dict(type="codex", mode=body["mode"], prompt=payload["prompt"], model=payload["model"],
                             effort=payload.get("reasoning"), size=payload.get("size", "1024x1024"),
                             quality=payload.get("quality", "auto"), references=references, **common)
                if "instructions" in payload:
                    retry["instructions"] = payload["instructions"]
            elif kind == "extract":
                retry = dict(type="extract", text=payload["text"], **common)
            else:
                retry = dict(type="media", kind=kind, job=payload["job"], upscale=payload.get("upscale", {}),
                             fileSlots=dict(zip(payload.get("files", {}), references)), **common)
            job["retry"] = self.replay_snapshot(retry)
            job = self.replay_snapshot(job)
            job["credential"] = slot  # Credential selector, never a secret.
            self.jobs.insert(0, job)
            self.trim()
            snapshot = self.public_job(job)
            threading.Thread(target=self.upload_job, args=(job, base, route, token, payload),
                             daemon=True).start()
            return snapshot
        except Exception:
            for p in (self.home/"references").glob(local_id+"-*"):
                p.unlink(missing_ok=True)
            raise

    def transfer_progress(self, job, status, done, total):
        with self.lock:
            require(job in self.jobs and job["status"] == status, "任务已取消", 409)
            job.update(transferBytes=done, transferTotal=total)

    def transfer_failed(self, job, status, stage, exc, token=""):
        with self.lock:
            if job in self.jobs and job["status"] == status:
                job.pop("progress", None)
                job.update(status="failed", stage=stage,
                           errorMessage=self.scrub(str(exc)) if isinstance(exc, Error) else "连接或本地存储异常，请重试",
                           finished=int(time.time()*1000))
                code = safe_error_code(getattr(exc, "code", ""), token, *(self.config.get(k) for k in TOKENS))
                if code:
                    http_status = getattr(exc, "upstream_status", None)
                    message = http_error_message(http_status, code) if http_status else with_error_code(describe_error(code), code)
                    job["result"] = dict(job.get("result") or {}, errorCode=code, errorMessage=message)
                    if http_status:
                        job["result"]["httpStatus"] = http_status
                    job["errorMessage"] = message
                if status == "downloading":
                    job["downloadFailed"] = True
                    if download_status(exc) in {404, 410}:
                        self.expire_download(job)
                self.save("jobs", self.jobs)

    def expire_download(self, job):
        self.clear_resume_parts(job)
        job.pop("progress", None)
        job.update(status="failed", stage="缓存已过期", downloadExpired=True, downloadFailed=False,
                   errorMessage=DOWNLOAD_EXPIRED, finished=int(time.time()*1000),
                   transferBytes=0, transferTotal=0)
        job.pop("pendingDownloads", None)
        self.save("jobs", self.jobs)

    def upload_job(self, job, base, route, token, payload):
        try:
            response = self.transport(base+"/"+route, "POST", token, payload, expected=202,
                                      on_upload=lambda done, total: self.transfer_progress(job, "uploading", done, total))
            upstream_id = response.get("jobId")
            require(isinstance(upstream_id, str) and ID.fullmatch(upstream_id), "任务地址无效", 502)
            url = service_link(base, response.get("statusUrl"))
            require(url == base+"/v1/jobs/"+upstream_id and response.get("status", "queued") == "queued"
                    and not (len(token) >= 8 and token in upstream_id) and upstream_id != token,
                    "任务地址或状态无效", 502)
            with self.lock:
                if job in self.jobs and job["status"] == "uploading":
                    job.update(jobId=upstream_id, statusUrl=url, status="queued", stage="等待处理",
                               statusSince=int(time.time()*1000), transferBytes=0, transferTotal=0)
                    self.save("jobs", self.jobs)
                    return
            # Cancellation may race with acceptance after the last byte was sent.
            self.transport(url+"/cancel", "POST", token, {})
        except Exception as exc:
            self.transfer_failed(job, "uploading", "上传失败", exc, token)

    def codex(self, body):
        mode = body.get("mode")
        require(mode in {"text", "image", "vision"}, "请选择创作模式")
        payload = dict(backend="direct", prompt=nonblank(body.get("prompt"), "请输入提示词"),
                       model=nonblank(body.get("model"), "请选择模型或输入模型 ID"))
        require(len(payload["prompt"]) <= 100000, "提示词过长")
        if "instructions" in body:
            require(isinstance(body["instructions"], str), "系统提示词格式无效")
            instructions = body["instructions"].strip()
            require(len(instructions) <= 20000, "系统提示词最多 20000 字")
            if instructions:
                payload["instructions"] = instructions
        if body.get("effort"):
            payload["reasoning"] = nonblank(body["effort"])
        if mode == "image":
            payload.update(count=1, size=body.get("size", "1024x1024"), quality=body.get("quality", "auto"))
        refs, images, total = [], [], 0
        for item in body.get("images", []):
            mime = item.get("mimeType")
            require(isinstance(mime, str) and mime.startswith("image/"), "请选择图片素材")
            raw = decoded(item.get("dataBase64"), mime)
            total += len(raw)
            require(total <= 50*MIB, "参考图片合计超过 50 MiB", 413)
            name = str(item.get("name", "参考图"))[:200]
            images.append(dict(name=name, mimeType=mime, dataBase64=item["dataBase64"]))
            refs.append((name, mime, raw))
        require(mode != "vision" or images, "请添加参考图片")
        if images:
            payload["images"] = images
        return self.submit("codex", "codex", "v1/image" if mode == "image" else "v1/text",
                           payload, refs, body, {"text":"生文", "image":"生图", "vision":"识图"}[mode])

    def media(self, body):
        kind, job = body.get("kind"), body.get("job")
        require(kind in {"media", "studio", "llm"} and isinstance(job, dict) and "assets" not in job,
                "请使用文件槽位上传素材")
        payload = dict(kind=kind, job=copy.deepcopy({k: v for k, v in job.items() if k not in {"workflowDraft", "draftFiles", "draftReferences"}}))
        files = body.get("files", {})
        require(isinstance(files, dict))
        if kind == "studio" and job.get("task") != "audio.clone":
            require(job.get("task") == "video.studio" and job.get("consent") is True and
                    job.get("mode") in {"swap", "refine", "wan_refine", "upscale"} and
                    job.get("algorithm", "v4") in {"v4", "fast"} and job.get("variant", "1a") in {"1a","1b","1c"} and
                    isinstance(job.get("upscale", False), bool) and
                    (job["mode"] != "upscale" or job.get("upscale") is True),
                    "请选择高级视频工坊模式，并确认素材授权")
        if kind == "llm":
            require(not files and not body.get("upscale"), "语言模型不接受素材槽位")
            nonblank(job.get("profile"), "请选择模型")
            nonblank(job.get("prompt"), "请输入提示词")
        validate_media_job(kind, job, files)
        if payload["job"].get("loras") == []:
            payload["job"].pop("loras")
        refs, total = [], 0
        if kind != "llm":
            payload["files"] = {}
            for slot, item in files.items():
                require(re.fullmatch(r"[A-Za-z0-9_]{1,64}", slot), "素材槽位无效")
                mime = item.get("mime")
                raw = decoded(item.get("data"), mime)
                total += len(raw)
                require(total <= MAX_BINARY, "素材合计过大，请缩短视频或减少图片", 413)
                refs.append((slot, mime, raw))
                payload["files"][slot] = dict(mime=mime, data=item["data"])
        upscale = body.get("upscale") or {}
        if kind == "media" and upscale.get("enabled"):
            require(upscale.get("mode") in MODES, "请选择画质增强模式")
            payload["upscale"] = dict(enabled=True, mode=upscale["mode"])
        catalog = self.catalogs.get("mediaCatalog") if kind != "llm" or self.config["llmReuseMedia"] else None
        body_limit = min(MAX_BODY, catalog_limit(catalog, "max_body_bytes", MAX_BODY))
        require(len(pack_json(payload)) <= body_limit, "上传内容过大", 413)
        return self.submit(kind, kind, "v1/jobs", payload, refs, body,
                           "语音合成 (TTS · 参考音色)" if job.get("task") == "audio.clone" else "视频换脸" if kind == "studio" else "语言模型" if kind == "llm" else "媒体任务")

    def extract(self, body):
        return self.submit("media", "extract", "v1/extract/video",
                           {"text": nonblank(body.get("text"), "请输入分享内容")}, [], body, "视频提取")

    def inline_snapshot(self, session):
        return {k: v for k, v in session.items() if not k.startswith("_")}

    def inline_start(self, body):
        text = nonblank(body.get("text"), "请输入分享内容")
        base, token = self.credentials("media")
        require(len(self.inline_extracts) < 32, "临时提取数量过多，请稍后重试", 429)
        ident = uuid.uuid4().hex
        session = dict(id=ident, status="running", stage="正在提取抖音视频…",
                       transferBytes=0, transferTotal=0, errorCode="", errorMessage="",
                       mime="", filename="", size=0, _cancel=threading.Event(),
                       _path=self.extract_dir / ("extract-" + ident + ".mp4"),
                       _upstream=None)
        timer = threading.Timer(INLINE_EXTRACT_TTL, self.inline_expire, args=(ident,))
        timer.daemon = True
        session["_timer"] = timer
        self.inline_extracts[ident] = session
        timer.start()
        snapshot = self.inline_snapshot(session)
        threading.Thread(target=self.inline_worker, args=(session, base, token, text), daemon=True).start()
        return snapshot

    @staticmethod
    def inline_unlink(session):
        # On Windows a download/response may still hold the file open.
        # Its owner also cleans up in finally when the handle has closed.
        try:
            session["_path"].unlink(missing_ok=True)
        except OSError:
            pass

    def inline_expire(self, ident):
        with self.lock:
            session = self.inline_extracts.get(ident)
            if session:
                self.inline_stop(session, delete=True)

    def inline_stop(self, session, delete=False):
        session["_cancel"].set()
        upstream = session.pop("_upstream", None)
        if upstream:
            threading.Thread(target=self.inline_cancel_upstream, args=upstream, daemon=True).start()
        session.update(status="cancelled", stage="已取消", url="", size=0)
        self.inline_unlink(session)
        if delete:
            session["_timer"].cancel()
            self.inline_extracts.pop(session["id"], None)
        return self.inline_snapshot(session)

    def inline_cancel_upstream(self, url, token):
        try:
            self.transport(url+"/cancel", "POST", token, {})
        except Exception:
            pass

    def inline_worker(self, session, base, token, text):
        cancel = session["_cancel"]
        path = session["_path"]
        deadline = time.monotonic() + 300
        def check():
            if cancel.is_set():
                raise Error("已取消")
            if time.monotonic() >= deadline:
                raise Error(EXTRACT_ERRORS["EXTRACT_TIMEOUT"], code="EXTRACT_TIMEOUT")
        try:
            check()
            response = self.transport(base+"/v1/extract/video", "POST", token, {"text": text}, expected=202)
            ident = response.get("jobId")
            require(isinstance(ident, str) and ID.fullmatch(ident), "任务地址无效", 502)
            url = service_link(base, response.get("statusUrl"))
            require(url == base+"/v1/jobs/"+ident and response.get("status", "queued") == "queued",
                    "任务地址或状态无效", 502)
            with self.lock:
                if cancel.is_set():
                    threading.Thread(target=self.inline_cancel_upstream, args=(url, token), daemon=True).start()
                    return
                session["_upstream"] = (url, token)
            while True:
                check()
                response = self.transport(url, "GET", token)
                status = response.get("status")
                require(status in STATUS, "服务任务状态无效", 502)
                if status in TERMINAL:
                    with self.lock:
                        session.pop("_upstream", None)
                    break
                cancel.wait(1)
            check()
            if status == "failed":
                code = extract_error_code(response, "EXTRACT_FAILED", token, *(self.config.get(k) for k in TOKENS))
                raise Error(describe_error(code), code=code)
            if status == "cancelled":
                with self.lock:
                    session.update(status="cancelled", stage="已取消")
                return
            require(status == "completed", "视频提取未完成", 502)
            artifacts = response.get("result", {}).get("artifacts") or []
            item = next((a for i, a in enumerate(artifacts) if a.get("index", i) == 0), {})
            require(item.get("mime", item.get("mimeType")) == "video/mp4", "产物格式无效", 502)
            download = service_link(base, item.get("url", item.get("downloadUrl")))
            require(download == url+"/artifacts/0", "产物地址无效", 502)
            size = item.get("size")
            if type(size) is int and size > EXTRACT_LIMIT:
                raise Error(EXTRACT_ERRORS["EXTRACT_TOO_LARGE"], code="EXTRACT_TOO_LARGE")
            require(size is None or type(size) is int and size > 0, "产物大小无效", 502)
            with self.lock:
                check()
                session.update(status="downloading", stage="正在下载视频", transferTotal=size or 0)
            def progress(done, total):
                with self.lock:
                    check()
                    if max(done, total) > EXTRACT_LIMIT:
                        raise Error(EXTRACT_ERRORS["EXTRACT_TOO_LARGE"], code="EXTRACT_TOO_LARGE")
                    session.update(transferBytes=done, transferTotal=total or size or 0)
            with self.lock:
                if self.download_lock.locked():
                    session["stage"] = "排队下载结果"
            while not self.download_lock.acquire(timeout=0.3):
                check()
            try:
                with self.lock:
                    check()
                    session["stage"] = "正在下载视频"
                actual = self.resume_artifact(download, token, path, size, EXTRACT_LIMIT, progress)
            finally:
                self.download_lock.release()
            require(0 < actual <= EXTRACT_LIMIT and (size is None or actual == size)
                    and path.stat().st_size == actual, "产物下载不完整", 502)
            with self.lock:
                check()
                session.update(status="completed", stage="已完成", mime="video/mp4", filename="抖音视频.mp4",
                               size=actual, transferBytes=actual, transferTotal=actual,
                               url="/api/extract/inline/"+session["id"]+"/file")
        except Exception as exc:
            with self.lock:
                if not cancel.is_set():
                    code = safe_error_code(getattr(exc, "code", ""), token, *(self.config.get(k) for k in TOKENS))
                    http_status = getattr(exc, "upstream_status", None)
                    message = http_error_message(http_status, code) if http_status else describe_error(code or "EXTRACT_FAILED")
                    if not code and not http_status:
                        code = "EXTRACT_FAILED"
                    if code == "TIMEOUT" and not http_status:
                        code, message = "EXTRACT_TIMEOUT", EXTRACT_ERRORS["EXTRACT_TIMEOUT"]
                    session.update(status="failed", stage="提取失败", errorCode=code, errorMessage=message)
        finally:
            with self.lock:
                upstream = session.pop("_upstream", None)
                if cancel.is_set() or session["status"] != "completed":
                    self.inline_unlink(session)
            if upstream:
                self.inline_cancel_upstream(*upstream)

    def close_inline(self):
        with self.lock:
            for session in list(self.inline_extracts.values()):
                self.inline_stop(session, delete=True)

    def job_credentials(self, job):
        base, token = self.credentials(job["credential"])
        require(base == job["base"], "服务地址已变化，请恢复原连接后重试")
        return base, token

    def poll(self, job):
        with self.lock:
            if job["status"] in TERMINAL | TRANSFERS or job["localId"] in self.polling:
                return self.public_job(job)
            base, token = self.job_credentials(job)
            self.polling.add(job["localId"])
        try:
            response = self.transport(service_link(base, job["statusUrl"]), "GET", token)
            with self.lock:
                if job not in self.jobs or job["status"] in TERMINAL | TRANSFERS:
                    return self.public_job(job)
                return self.apply_poll(job, base, token, response)
        finally:
            with self.lock:
                self.polling.discard(job["localId"])

    def artifact_specs(self, job, base, items, saved=False):
        require(isinstance(items, list), "产物列表无效", 502)
        specs = []
        limit = 50*MIB if job["kind"] == "codex" else MAX_ARTIFACT
        for i, item in enumerate(items):
            require(isinstance(item, dict), "产物格式无效", 502)
            mime = item.get("mime", item.get("mimeType", "image/png"))
            require(isinstance(mime, str) and mime in MIME_EXT, "产物格式无效", 502)
            index = item.get("index", i)
            require(type(index) is int and index >= 0 and index not in {a[0] for a in specs},
                    "产物编号无效", 502)
            url = service_link(base, item.get("url", item.get("downloadUrl")))
            require(url == job["statusUrl"]+"/artifacts/"+str(index), "产物地址无效", 502)
            size = item.get("size")
            require(size is None or type(size) is int and 0 < size <= limit, "产物超过大小限制", 502)
            if saved:
                require({"index", "mime", "url", "size", "limit"} <= item.keys()
                        and type(item["limit"]) is int and item["limit"] == limit, "产物下载记录无效", 502)
            specs.append((index, mime, url, size, limit))
        return specs

    def start_download(self, job, token, specs, result):
        total = sum(a[3] for a in specs) if all(a[3] is not None for a in specs) else 0
        stage = "排队下载结果" if self.download_lock.locked() else "正在下载结果"
        first = self.resume_path(job, specs[0][0])
        offset = first.stat().st_size if first.exists() else 0
        size, limit = specs[0][3:]
        if offset > limit or size is not None and offset >= size:
            offset = 0
        job.update(status="downloading", stage=stage, transferBytes=offset, transferTotal=total,
                   statusSince=int(time.time()*1000), result=result, errorMessage="", downloadFailed=False,
                   pendingDownloads=[dict(zip(("index", "mime", "url", "size", "limit"), a)) for a in specs])
        job.pop("progress", None)
        job.pop("finished", None)
        job.pop("downloadExpired", None)
        self.save("jobs", self.jobs)
        snapshot = self.public_job(job)
        threading.Thread(target=self.download_job, args=(job, token, specs, result), daemon=True).start()
        return snapshot

    def redownload(self, job):
        with self.lock:
            require(job in self.jobs and self.can_redownload(job), "此任务无法重新下载", 409)
            require(job["localId"] not in self.polling, "正在查询任务，请稍候", 409)
            base, token = self.job_credentials(job)
            url = service_link(base, job["statusUrl"])
            try:
                specs = self.artifact_specs(job, base, job.get("pendingDownloads", []), saved=True)
            except Error:
                specs = []  # Re-fetch authoritative specs if the saved record is invalid.
            if specs:
                return self.start_download(job, token, specs, job.get("result") or {})
            self.polling.add(job["localId"])
        try:
            response = self.transport(url, "GET", token)
            with self.lock:
                require(job in self.jobs and self.can_redownload(job), "此任务无法重新下载", 409)
                require(response.get("status") == "completed", "服务端任务尚无可下载结果", 409)
                raw = response.get("result")
                require(isinstance(raw, dict) and raw.get("artifacts"), "服务端任务没有可下载产物", 409)
                return self.apply_poll(job, base, token, response)
        except Exception as exc:
            if download_status(exc) in {404, 410}:
                with self.lock:
                    if job in self.jobs and self.can_redownload(job):
                        self.expire_download(job)
                raise Error(DOWNLOAD_EXPIRED, 410) from None
            raise
        finally:
            with self.lock:
                self.polling.discard(job["localId"])

    def apply_poll(self, job, base, token, response):
        status = response.get("status")
        require(status in STATUS, "服务任务状态无效", 502)
        raw = response.get("result") or {}
        require(isinstance(raw, dict), "服务结果格式无效", 502)
        fields = ("text","effectiveModel","reasoningEffort","usage","questions","backend","taskId",
                  "task","profile","upscaled","upscaleModel","title","duration","width","height","fps","stats","gpus","upscaleGpus")
        result = {k: raw[k] for k in fields if k in raw} if status != "failed" else {}
        # Keep GPU allocation from either upstream result or media metadata.
        meta = response.get("mediaMeta")
        if status != "failed" and isinstance(meta, dict):
            for field in ("upscaleGpus", "gpus"):
                if not (isinstance(result.get(field), list) and result[field]) and isinstance(meta.get(field), list) and meta[field]:
                    result[field] = meta[field]
        result = self.scrub(result)
        # The request's credential may have changed in settings during the network call.
        def redact(value):
            if isinstance(value, str):
                return value.replace(token, "••••") if token else value
            if isinstance(value, list):
                return [redact(item) for item in value]
            if isinstance(value, dict):
                return {key: redact(item) for key, item in value.items() if token != key and (len(token) < 8 or token not in key)}
            return value
        result = redact(result)
        specs = self.artifact_specs(job, base, raw.get("artifacts") or []) if status == "completed" else []
        progress = sanitize_progress(response.get("progress"), token, *(self.config.get(k) for k in TOKENS)) \
            if status not in TERMINAL and job.get("kind") in {"media", "studio"} else None
        if progress:
            job["progress"] = progress
        else:
            job.pop("progress", None)
        if specs:
            return self.start_download(job, token, specs, result)
        error = ""
        if status == "failed":
            upstream = raw.get("error") if isinstance(raw.get("error"), dict) else {}
            outer = response.get("error") if isinstance(response.get("error"), dict) else {}
            code = response_error_code(response, token, *(self.config.get(k) for k in TOKENS))
            if not code and job.get("kind") == "extract":
                code = "EXTRACT_FAILED"
            if code:
                result["errorCode"] = code
            error = describe_error(code)
            if code not in EXTRACT_ERRORS:
                error = with_error_code(error, code)
                for details in (upstream.get("details"), raw.get("details"), outer.get("details"), response.get("details")):
                    if isinstance(details, dict):
                        detail = safe_error_detail(redact(self.scrub(details.get("text"))))
                        if detail:
                            result["errorDetail"] = detail
                            error += " · 上游说明：" + detail
                            break
        self.finish_poll(job, status, STAGES.get(response.get("stage"), STAGES[status]), result, [], error)
        return self.public_job(job)

    def finish_poll(self, job, status, stage, result, artifacts, error=""):
        result = dict(result, artifacts=artifacts)
        if error:
            result["errorMessage"] = error
        now = int(time.time()*1000)
        if status != job["status"]:
            job["statusSince"] = now
        if status in TERMINAL:
            job["finished"] = now
            job.pop("progress", None)
        job.update(status=status, stage=stage, result=result, artifacts=artifacts, errorMessage=error,
                   transferBytes=0, transferTotal=0)
        if status == "completed":
            job.pop("pendingDownloads", None)
            job.pop("downloadExpired", None)
            job.pop("downloadFailed", None)
        self.save("jobs", self.jobs)

    def resume_artifact(self, url, token, part, size, limit, progress):
        stalls = 0
        reset_range = False
        for attempt in range(24):
            prev_offset = part.stat().st_size if part.exists() else 0
            if prev_offset > limit or size is not None and prev_offset >= size:
                part.write_bytes(b"")
                prev_offset = 0
            progress(prev_offset, size or 0)  # Also checks cancellation/deletion.
            try:
                actual = self.transport(url, "GET", token, limit=limit, destination=part,
                                        on_download=progress, resume=True)
                require(0 < actual <= limit and part.stat().st_size == actual
                        and (size is None or actual == size), "产物下载不完整", 502)
                return actual
            except Exception as exc:
                if download_status(exc) == 416 and prev_offset > 0 and not reset_range:
                    part.write_bytes(b"")
                    reset_range = True
                    stalls += 1
                elif transient_download_error(exc):
                    new_offset = part.stat().st_size if part.exists() else 0
                    stalls = 0 if new_offset > prev_offset else stalls+1
                else:
                    raise
                if attempt == 23 or stalls >= 5:
                    raise
                time.sleep(DOWNLOAD_RETRY_DELAY if stalls else min(DOWNLOAD_RETRY_DELAY, 0.5))

    def download_job(self, job, token, specs, result):
        artifacts, staged = [], []
        sizes = [a[3] for a in specs]
        received = 0
        acquired = False

        def check():
            require(job in self.jobs and job["status"] == "downloading", "任务已取消", 409)

        try:
            with self.lock:
                check()
                if self.download_lock.locked():
                    job["stage"] = "排队下载结果"
            while not self.download_lock.acquire(timeout=0.3):
                with self.lock:
                    check()
                    job["stage"] = "排队下载结果"
            acquired = True
            with self.lock:
                check()
                job["stage"] = "正在下载结果"
            for pos, (index, mime, url, size, limit) in enumerate(specs):
                filename = job["localId"]+"-"+str(index)+MIME_EXT[mime]
                path = self.home/"artifacts"/filename
                part = self.resume_path(job, index)
                staged.append((part, path))

                def progress(done, total):
                    if total > 0:
                        sizes[pos] = total
                    self.transfer_progress(job, "downloading", received+done,
                                           sum(sizes) if all(n is not None for n in sizes) else 0)

                actual = self.resume_artifact(url, token, part, size, limit, progress)
                sizes[pos] = actual
                progress(actual, actual)
                received += actual
                artifacts.append(dict(index=index, mime=mime, mimeType=mime, kind=mime.split("/")[0],
                                      size=actual, filename=filename, url="/media/artifacts/"+filename))
            with self.lock:
                check()
                for part, path in staged:
                    os.replace(part, path)
                self.clear_resume_parts(job)
                self.finish_poll(job, "completed", "已完成", result, artifacts)
        except Exception as exc:
            self.transfer_failed(job, "downloading", "下载失败", exc, token)
        finally:
            with self.lock:
                if job not in self.jobs or job["status"] == "cancelled" or job.get("downloadExpired"):
                    self.clear_resume_parts(job)
            if acquired:
                self.download_lock.release()

    def cancel(self, job):
        if job["status"] in TRANSFERS:
            job.update(status="cancelled", stage="已取消", finished=int(time.time()*1000))
            job.pop("progress", None)
            self.save("jobs", self.jobs)
        elif job["status"] not in TERMINAL:
            base, token = self.job_credentials(job)
            response = self.transport(service_link(base, job["statusUrl"]+"/cancel"), "POST", token, {})
            if response.get("status") == "cancelled":
                job.update(status="cancelled", stage="已取消", finished=int(time.time()*1000))
                job.pop("progress", None)
            else:
                job.update(stage="已请求取消，等待服务确认")
            self.save("jobs", self.jobs)
        if job["status"] == "cancelled":
            self.clear_resume_parts(job)
        return self.public_job(job)

    def artifact(self, source):
        if isinstance(source, dict):
            source = source.get("filename", source.get("url"))
        require(isinstance(source, str), "请选择本地产物")
        source = source.removeprefix("/media/artifacts/")
        source = media_name(source)
        artifact = next((a for job in self.jobs for a in job.get("artifacts", []) if a["filename"] == source), None)
        require(artifact is not None, "本地产物不存在", 404)
        return artifact, self.local_media_file("artifacts", source).read_bytes()

    def reference_file(self, source):
        if isinstance(source, dict):
            source = source.get("filename", source.get("url"))
        require(isinstance(source, str), "请选择本地参考素材")
        name = media_name(source.removeprefix("/media/references/"))
        ref = next((r for job in self.jobs
                    for r in job.get("references", []) + job.get("draftReferences", [])
                    if r.get("filename") == name), None)
        require(ref is not None, "本地参考素材不存在", 404)
        return ref, self.local_media_file("references", name).read_bytes()

    def local_media_file(self, directory, name):
        path = self.home/directory/media_name(name)
        require(path.parent.resolve() == path.parent and not path.is_symlink() and path.is_file(),
                "文件不存在", 404)
        return path

    def public_library_item(self, item):
        available = item["type"] == "text"
        if not available:
            try:
                self.local_media_file("library", item.get("filename"))
                available = True
            except Error:
                pass
        return dict(item, available=available)

    def public_library(self):
        return dict(self.library, items=[self.public_library_item(i) for i in self.library["items"]])

    def save_library(self, library, media=None):
        """Publish metadata only after the new file exists; retire old files after commit."""
        previous = {i["filename"] for i in self.library["items"] if i.get("filename")}
        current = {i["filename"] for i in library["items"] if i.get("filename")}
        directory = self.home/"library"
        require(directory.resolve() == directory, "素材库路径无效")
        path = None
        try:
            if media is not None:
                filename, raw = media
                path = directory/media_name(filename)
                atomic(path, raw)
            self.save("library", library)
        except Exception:
            if path is not None:
                path.unlink(missing_ok=True)
            raise
        self.library = library
        for filename in previous - current:
            (directory/media_name(filename)).unlink(missing_ok=True)

    @staticmethod
    def library_folder_id(library, folder_id):
        require(folder_id is None or isinstance(folder_id, str) and
                any(f["id"] == folder_id for f in library["folders"]), "素材库目录不存在")
        return folder_id

    @staticmethod
    def library_name_taken(library, name, parent_id, exclude=None):
        return any(f["parentId"] == parent_id and f["id"] != exclude and
                   f["name"].strip().casefold() == name.casefold() for f in library["folders"])

    @staticmethod
    def new_library_folder(name, parent_id):
        now = int(time.time()*1000)
        return dict(id=uuid.uuid4().hex, name=name, parentId=parent_id, created=now, updated=now)

    @staticmethod
    def validate_library_tree(library):
        parents = {f["id"]: f["parentId"] for f in library["folders"]}
        for folder_id in parents:
            seen = set()
            while folder_id is not None:
                require(folder_id in parents and folder_id not in seen, "目录不能移动到自身或子目录")
                seen.add(folder_id)
                require(len(seen) <= 8, "素材库目录最多 8 层")
                folder_id = parents[folder_id]

    def library_folder(self, body, folder_id=None, delete=False):
        library = copy.deepcopy(self.library)
        folders = library["folders"]
        folder = next((f for f in folders if f["id"] == folder_id), None)
        require(folder_id is None or folder is not None, "素材库目录不存在", 404)
        now = int(time.time()*1000)
        if delete:
            mode = body.get("mode", "move_to_parent")
            require(mode in ("move_to_parent", "delete_all", "reject_nonempty"), "目录删除方式无效")
            children = [f for f in folders if f["parentId"] == folder_id]
            items = [i for i in library["items"] if i["folderId"] == folder_id]
            if mode == "reject_nonempty":
                require(not children and not items, "目录非空")
            if mode == "delete_all":
                descendants, pending = {folder_id}, list(children)
                while pending:
                    child = pending.pop()
                    descendants.add(child["id"])
                    pending.extend(f for f in folders if f["parentId"] == child["id"])
                library["folders"] = [f for f in folders if f["id"] not in descendants]
                library["items"] = [i for i in library["items"] if i["folderId"] not in descendants]
            else:
                folders.remove(folder)
                parent_id = folder["parentId"]
                for child in children:
                    name, base, sequence = child["name"], child["name"], 2
                    while self.library_name_taken(library, name, parent_id, child["id"]):
                        suffix = f" ({sequence})"
                        name = base[:80-len(suffix)].rstrip() + suffix
                        sequence += 1
                    child.update(name=name, parentId=parent_id, updated=now)
                for item in items:
                    item.update(folderId=parent_id, updated=now)
            self.save_library(library)
            return dict(ok=True, library=self.public_library())

        name = nonblank(body.get("name", folder["name"] if folder else None), "请输入目录名称")
        require(len(name) <= 80, "目录名称最多 80 字")
        parent_id = self.library_folder_id(library, body.get("parentId", folder["parentId"] if folder else None))
        require(not self.library_name_taken(library, name, parent_id, folder_id), "同级目录名称已存在")
        if folder is None:
            folder = self.new_library_folder(name, parent_id)
            folders.append(folder)
        else:
            folder.update(name=name, parentId=parent_id, updated=now)
        self.validate_library_tree(library)
        self.save_library(library)
        return dict(folder=folder, library=self.public_library())

    @staticmethod
    def library_tags(tags):
        require(isinstance(tags, list) and len(tags) <= 20, "最多 20 个标签")
        result = []
        for tag in tags:
            require(isinstance(tag, str) and len(tag.strip()) <= 40, "标签最多 40 字")
            tag = tag.strip()
            if tag and tag not in result:
                result.append(tag)
        return result

    def library_source(self, source):
        require(isinstance(source, dict), "素材来源格式无效")
        result = dict(module="", role="import", taskLabel="", jobId="")
        for key in result:
            if key in source:
                require(isinstance(source[key], str), "素材来源格式无效")
                result[key] = source[key]
        require(result["role"] in ("input", "output", "import"), "素材来源类型无效")
        return self.replay_snapshot(result)

    @staticmethod
    def library_media_metadata(item, mime, size):
        filename = item["id"]+"-"+uuid.uuid4().hex+MIME_EXT[mime]
        item.update(filename=filename, mime=mime, size=size, url="/media/library/"+filename)
        return filename

    def library_item(self, body, item_id=None, delete=False):
        library = copy.deepcopy(self.library)
        items = library["items"]
        old = next((i for i in items if i["id"] == item_id), None)
        require(item_id is None or old is not None, "素材不存在", 404)
        if delete:
            items.remove(old)
            self.save_library(library)
            return dict(ok=True, library=self.public_library())

        kind = body.get("type", old["type"] if old else None)
        require(kind in ("text", "image", "video", "audio") and (not old or kind == old["type"]), "素材类型无效")
        now = int(time.time()*1000)
        item = dict(old or dict(id=uuid.uuid4().hex, type=kind, title="", folderId=None,
                                favorite=True, text="", tags=[], size=0, created=now))
        item["updated"] = now
        item["folderId"] = self.library_folder_id(library, body.get("folderId", item["folderId"]))
        if "favorite" in body:
            require(type(body["favorite"]) is bool, "收藏标记无效")
            item["favorite"] = body["favorite"]
        if not old or "text" in body:
            value = body.get("text", "")
            require(isinstance(value, str) and len(value) <= (200000 if kind == "text" else 20000)
                    and (kind != "text" or value.strip()), "素材正文为空或超过长度限制")
            item["text"] = value
        if "tags" in body:
            item["tags"] = self.library_tags(body["tags"])
        if not old:
            item["source"] = self.library_source(body.get("source", {}))
        title = body.get("title", item["title"])
        require(isinstance(title, str), "素材标题无效")
        payloads = [key for key in ("fromArtifact", "fromReference", "dataBase64") if key in body]
        require(len(payloads) <= 1 and ("mime" not in body or payloads), "请选择一种素材来源")
        media, source_name = None, ""
        if kind == "text":
            require(not payloads, "文本素材无需媒体文件")
        elif payloads:
            key = payloads[0]
            if key == "dataBase64":
                mime = body.get("mime")
                require(isinstance(mime, str) and mime in MIME_EXT and mime.startswith(kind+"/"),
                        "素材格式与类型不匹配")
                raw = decoded(body[key], mime)
            else:
                meta, raw = (self.artifact if key == "fromArtifact" else self.reference_file)(body[key])
                mime = meta.get("mime")
                source_name = meta.get("name") or meta["filename"]
            require(isinstance(mime, str) and mime in MIME_EXT and mime.startswith(kind+"/"), "素材格式与类型不匹配")
            require(bool(raw), "素材文件为空")
            media = (self.library_media_metadata(item, mime, len(raw)), raw)
        else:
            require(old is not None, "请添加媒体文件")
        if kind == "text":
            default_title = item["text"].strip()[:32]
        else:
            default_title = source_name or kind
        item["title"] = title.strip() or default_title
        if old:
            items[items.index(old)] = item
        else:
            items.append(item)
        self.save_library(library, media)
        return dict(item=self.public_library_item(item), library=self.public_library())

    def ensure_legacy_library_folder(self, library, name, parent_id=None):
        # Legacy group names had no length restriction; don't reject those old records.
        name = name.strip()[:80].rstrip()
        existing = next((f for f in library["folders"] if f["parentId"] == parent_id and
                         f["name"].strip().casefold() == name.casefold()), None)
        if existing is None:
            existing = self.new_library_folder(name, parent_id)
            library["folders"].append(existing)
        return existing["id"]

    def mirror_legacy_item(self, legacy, directory):
        library = copy.deepcopy(self.library)
        items = library["items"]
        character = directory == "characters"
        legacy_key = "legacyCharacterId" if character else "legacyVoiceId"
        old = next((i for i in items if i.get(legacy_key) == legacy["id"]), None)
        now = int(time.time()*1000)
        item = dict(old or dict(id=uuid.uuid4().hex, favorite=True, created=legacy.get("created", now)))
        folder_id = self.ensure_legacy_library_folder(library, "角色 IP" if character else "音色素材")
        if character:
            folder_id = self.ensure_legacy_library_folder(library, legacy["group"], folder_id)
        item.update(type="image" if character else "audio", title=legacy["name"], folderId=folder_id,
                    text=legacy.get("prompt" if character else "transcript", ""), updated=now,
                    tags=["角色", legacy["group"]] if character else ["音色"],
                    source=dict(module="kids" if character else "media", role="import",
                                taskLabel="IP 角色" if character else "参考音色"))
        item[legacy_key] = legacy["id"]
        mime = legacy["mime"]
        media = None
        try:
            raw = self.local_media_file(directory, legacy["filename"]).read_bytes()
        except Error:
            # Keep a metadata record for a missing legacy file, and preserve any
            # previously saved independent library copy.
            if not old:
                self.library_media_metadata(item, mime, legacy.get("size", 0))
        else:
            same = (old and old.get("mime") == mime and old.get("size") == len(raw)
                    and self.public_library_item(old)["available"]
                    and self.local_media_file("library", old["filename"]).read_bytes() == raw)
            if not same:
                media = (self.library_media_metadata(item, mime, len(raw)), raw)
        if old:
            items[items.index(old)] = item
        else:
            items.append(item)
        self.save_library(library, media)

    def migrate_legacy_library(self):
        if self.library.get("migratedLegacy"):
            return
        library = copy.deepcopy(self.library)
        if self.characters["groups"]:
            root = self.ensure_legacy_library_folder(library, "角色 IP")
            for group in self.characters["groups"]:
                self.ensure_legacy_library_folder(library, group, root)
            self.save_library(library)
        for item in self.characters["items"]:
            self.mirror_legacy_item(item, "characters")
        for item in self.voices:
            self.mirror_legacy_item(item, "voices")
        # Individual mirrors are committed atomically and keyed by legacy ID,
        # so a restart before this marker is saved cannot duplicate assets.
        self.save_library(dict(self.library, migratedLegacy=True))

    def upscale_chain(self, job, body):
        mode = body.get("mode", "restore")
        require(mode in MODES, "请选择画质增强模式")
        artifact = next((a for a in job["artifacts"] if a["kind"] in {"image", "video"}), None)
        require(artifact is not None, "暂无可增强的产物")
        a, raw = self.artifact(artifact)
        kind = a["kind"]
        return self.media(dict(kind="media", job=dict(capability=kind+"_upscale", profile=mode),
                               files={kind: dict(mime=a["mime"], data=base64.b64encode(raw).decode())},
                               engineTag=body.get("engineTag", "media"), taskLabel=body.get("taskLabel", "超清增强"),
                               workflow=body.get("workflow"), **({"workflowDraft": body["workflowDraft"]} if isinstance(body.get("workflowDraft"), dict) else {})))

    def voice_item(self, body, item_id=None, delete=False):
        old = next((v for v in self.voices if v["id"] == item_id), None)
        require(item_id is None or old is not None, "音色不存在", 404)
        if delete:
            next_items = [v for v in self.voices if v is not old]
            self.save("voices", next_items)
            self.voices = next_items
            (self.home/"voices"/media_name(old["filename"])).unlink(missing_ok=True)
            return {"ok": True}
        item = dict(old or dict(id=uuid.uuid4().hex, transcript="", created=int(time.time()*1000)))
        item["name"] = nonblank(body.get("name", item.get("name")), "请输入音色名称")
        transcript = body.get("transcript", item["transcript"])
        require(isinstance(transcript, str) and len(transcript) <= 1000, "参考音频原文最多 1000 字")
        item["transcript"] = transcript
        new_file = None
        if "mime" in body or "dataBase64" in body:
            mime = body.get("mime")
            require(audio_mime(mime), "请选择支持的音频格式")
            raw = decoded(body.get("dataBase64"), mime, 48*MIB)
            filename = item["id"]+"-"+uuid.uuid4().hex[:8]+MIME_EXT[mime]
            new_file = self.home/"voices"/filename
            atomic(new_file, raw)
            item.update(mime=mime, size=len(raw), filename=filename, url="/media/voices/"+filename)
        require("filename" in item, "请添加参考音频")
        next_items = [item if v is old else v for v in self.voices] if old else [*self.voices, item]
        try:
            self.save("voices", next_items)
        except Exception:
            if new_file:
                new_file.unlink(missing_ok=True)
            raise
        self.voices = next_items
        if old and old["filename"] != item["filename"]:
            (self.home/"voices"/media_name(old["filename"])).unlink(missing_ok=True)
        self.mirror_legacy_item(item, "voices")
        return item

    def character_group(self, body, delete=False):
        name = nonblank(body.get("name"), "请输入 IP 分组名称")
        groups = self.characters["groups"]
        if delete:
            require(name in groups, "分组不存在", 404)
            require(not any(c["group"] == name for c in self.characters["items"]), "请先移除分组内的角色")
            groups.remove(name)
        elif name not in groups:
            groups.append(name)
        self.save("characters", self.characters)
        return self.characters

    def character_item(self, body, item_id=None, delete=False):
        items = self.characters["items"]
        old = next((c for c in items if c["id"] == item_id), None)
        require(item_id is None or old is not None, "角色不存在", 404)
        if delete:
            items.remove(old)
            self.save("characters", self.characters)
            (self.home/"characters"/old["filename"]).unlink(missing_ok=True)
            return self.characters
        item = dict(old or {"id": uuid.uuid4().hex, "prompt": "", "sourceEngine": "import"})
        for key in ("name", "group", "prompt", "sourceEngine"):
            if key in body:
                require(isinstance(body[key], str))
                item[key] = body[key].strip()
        nonblank(item.get("name"), "请输入角色名称")
        require(item.get("group") in self.characters["groups"], "请选择 IP 分组")
        if "fromArtifact" in body or "dataBase64" in body:
            if "fromArtifact" in body:
                a, raw = self.artifact(body["fromArtifact"])
                mime = a["mime"]
            else:
                mime = body.get("mime")
                raw = decoded(body["dataBase64"], mime)
            require(mime.startswith("image/"), "请选择角色图片")
            filename = item["id"]+"-"+uuid.uuid4().hex[:8]+MIME_EXT[mime]
            atomic(self.home/"characters"/filename, raw)
            item.update(filename=filename, mime=mime, url="/media/characters/"+filename)
        require("filename" in item, "请添加角色图片")
        if old:
            items[items.index(old)] = item
        else:
            items.append(item)
        self.save("characters", self.characters)
        if old and old["filename"] != item["filename"]:
            (self.home/"characters"/old["filename"]).unlink(missing_ok=True)
        self.mirror_legacy_item(item, "characters")
        return item

    def trim_video(self, body):
        ffmpeg = resolve_ffmpeg()
        if not ffmpeg:
            return {"available": False}
        mime = body.get("mime", "video/mp4")
        require(mime in {"video/mp4", "video/webm", "video/quicktime"}, "请选择视频文件")
        raw = decoded(body.get("dataBase64"), mime)
        start, end = float(body.get("startSec", 0)), float(body.get("endSec", 0))
        mode = body.get("studioMode")
        # Legacy callers without a mode retain the stricter preset.
        if mode is None and body.get("studio") is True:
            mode = "wan_refine"
        require(mode is None or mode in {"swap", "refine", "wan_refine", "upscale"}, "视频模式无效")
        seconds, frames, pixels, edge = video_limits(self.catalogs.get("mediaCatalog"), mode)
        require(0 <= start < end <= start+seconds, "请选择符合帧数限制的视频区间")
        duration = end - start
        # Leave room for audio/container overhead even for a full five-minute export.
        bitrate = min(4_000_000, max(32_000, int(MAX_TRIM_VIDEO * 8 * .85 / duration - 128_000)))
        with tempfile.TemporaryDirectory(dir=self.home) as tmp:
            inp, out = Path(tmp)/"input", Path(tmp)/"output.mp4"
            inp.write_bytes(raw)
            # Bound both edges and total pixels, preserving aspect ratio and even dimensions.
            scale = f"min(1,min({edge}/max(iw,ih),sqrt({pixels}/(iw*ih))))"
            cmd = [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "file,pipe",
                   "-ss", str(start), "-f", "matroska" if mime == "video/webm" else "mov",
                   "-i", str(inp), "-t", str(end-start), "-map", "0:v:0",
                   "-map", "0:a:0?", "-vf", f"scale='max(2,trunc(iw*{scale}/2)*2)':'max(2,trunc(ih*{scale}/2)*2)',fps=24",
                   "-frames:v", str(frames), "-c:v", "libx264", "-preset", "fast", "-pix_fmt", "yuv420p",
                   "-b:v", str(bitrate), "-maxrate", str(bitrate), "-bufsize", str(2*bitrate), "-c:a", "aac", "-b:a", "128k",
                   "-movflags", "+faststart", str(out)]
            try:
                subprocess.run(cmd, check=True, timeout=900, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                               creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
                require(0 < out.stat().st_size <= MAX_TRIM_VIDEO, "裁剪后视频仍然过大")
                return dict(available=True, mime="video/mp4", dataBase64=base64.b64encode(out.read_bytes()).decode())
            except (OSError, subprocess.SubprocessError):
                raise Error("视频裁剪失败，请检查格式或缩短区间") from None

    def asr_status(self):
        sensevoice = self.asr.status()
        streaming = self.streaming.model.status()
        return dict(sensevoice, sensevoice=sensevoice, streaming=streaming,
                    streamingNativeAvailable=streaming["nativeAvailable"])

    def voice_status(self):
        return dict(asr=self.asr_status(), polish=self.polish.status())

    def local_asr(self, method, path, body):
        try:
            if method == "GET" and path == "/api/local/asr/status":
                return self.asr_status()
            if method == "POST" and path == "/api/local/asr/warmup":
                return self.streaming.warmup(body.get("language", "zh"))
            if path.startswith("/api/local/asr/streaming/"):
                if method == "POST" and path.endswith("/download"):
                    self.streaming.model.start_download()
                elif method == "POST" and path.endswith("/cancel"):
                    self.streaming.model.cancel_download()
                elif method == "DELETE" and path.endswith("/model"):
                    self.streaming.delete_model()
                else:
                    raise Error("接口不存在", 404)
                return self.asr_status()
            if method == "POST" and path.startswith("/api/local/asr/stream/"):
                action = path.rsplit("/", 1)[-1]
                if action == "start":
                    return dict(sessionId=self.streaming.start_session(body.get("language", "zh")))
                sid = body.get("sessionId")
                require(isinstance(sid, str) and re.fullmatch(r"[a-f0-9]{32}", sid), "语音会话无效")
                if action == "chunk":
                    pcm = decoded(body.get("dataBase64"), "audio/wav", 64000)
                    return self.streaming.feed_chunk(sid, pcm)
                if action == "finish":
                    return self.streaming.finish_session(sid)
                if action == "cancel":
                    return self.streaming.cancel_session(sid)
            if method == "POST" and path == "/api/local/asr/download":
                self.asr.start_download()
                return self.asr_status()
            if method == "POST" and path == "/api/local/asr/cancel":
                self.asr.cancel_download()
                return self.asr_status()
            if method == "DELETE" and path == "/api/local/asr/model":
                self.asr.delete_model()
                return self.asr_status()
            if method == "POST" and path == "/api/local/asr/transcribe":
                mime = body.get("mime")
                require(isinstance(mime, str) and mime in AUDIO_FORMATS, "请选择支持的音频格式")
                save = body.get("saveToHistory", False)
                require(isinstance(save, bool), "任务保存参数无效")
                task_label = body.get("taskLabel", "离线语音识别")
                require(isinstance(task_label, str) and len(task_label) <= 200, "任务名称无效")
                language = body.get("language", "zh")
                require(language in ("zh", "auto"), "语音识别语言无效")
                audio = decoded(body.get("dataBase64"), mime)
                result = self.asr.transcribe_bytes(audio, mime, language)
                if body.get("autoPolish") is True:
                    polished = self.polish.polish(result["text"])
                    result.update(rawText=polished["rawText"], text=polished["polishedText"],
                                  polishSeconds=polished["seconds"], polishEngine=polished["engine"])
                if save:
                    local_id = uuid.uuid4().hex
                    job = dict(localId=local_id, jobId=local_id, kind="local_asr", engine="media",
                               engineTag="media", status="completed", stage="已完成", result=result,
                               artifacts=[], references=[self.store_ref(local_id, 0, "audio", mime, audio)],
                               created=int(time.time()*1000), autoPolish=body.get("autoPolish") is True,
                               taskLabel=task_label, model=result["engine"], errorMessage="", promptPreview="")
                    with self.lock:
                        self.jobs.insert(0, job)
                        self.trim()
                    return dict(result, localId=local_id)
                return result
        except AsrError as exc:
            raise Error(str(exc)) from None
        raise Error("接口不存在", 404)

    def local_voice(self, method, path, body):
        try:
            if method == "GET" and path == "/api/local/voice-pack/status":
                return self.voice_status()
            if method == "POST" and path == "/api/local/voice-pack/download-all":
                for model in (self.asr, self.streaming.model, self.polish):
                    if model.native_available():
                        model.start_download()
                return self.voice_status()
            if method == "POST" and path == "/api/local/polish/download":
                return self.polish.start_download()
            if method == "POST" and path == "/api/local/polish/cancel":
                return self.polish.cancel_download()
            if method == "DELETE" and path == "/api/local/polish/model":
                return self.polish.delete_model()
            if method == "POST" and path == "/api/local/polish/warmup":
                return self.polish.warmup()
            if method == "POST" and path == "/api/local/polish/run":
                return self.polish.polish(body.get("text"), body.get("mode", "auto"))
        except AsrError as exc:
            raise Error(str(exc)) from None
        raise Error("接口不存在", 404)

    def dispatch(self, method, path, body):
        if method == "POST" and path == "/api/extract/inline":
            return self.inline_start(body)
        inline = re.fullmatch(r"/api/extract/inline/([a-f0-9]{32})(/cancel)?", path)
        if inline:
            session = self.inline_extracts.get(inline[1])
            if method == "DELETE" and not inline[2]:
                if session:
                    self.inline_stop(session, delete=True)
                return {"ok": True}
            require(session is not None, "临时提取不存在或已过期", 404)
            if method == "GET" and not inline[2]:
                return self.inline_snapshot(session)
            if method == "POST" and inline[2]:
                return self.inline_stop(session)
        if path.startswith("/api/local/asr/"):
            return self.local_asr(method, path, body)
        if path.startswith(("/api/local/polish/", "/api/local/voice-pack/")):
            return self.local_voice(method, path, body)
        if method == "GET" and path == "/api/state":
            return self.state()
        if method == "POST":
            if path.startswith("/api/settings/"):
                slot = path.rsplit("/", 1)[-1]
                if slot in {"codex","media","llm","storage"}:
                    return self.settings(slot, body)
            if path in {"/api/codex/refresh","/api/media/refresh","/api/llm/refresh"}:
                return self.refresh(path.split("/")[2], body.get("force") is True)
            if path == "/api/codex/submit":
                return self.codex(body)
            if path == "/api/media/submit":
                return self.media(body)
            if path in {"/api/media/extract", "/api/extract/video"}:
                return self.extract(body)
            if path == "/api/jobs/clear":
                for job in list(self.jobs):
                    self.remove(job)
                self.save("jobs", self.jobs)
                return self.state()
            if path == "/api/local/trim-video":
                return self.trim_video(body)
        match = re.fullmatch(r"/api/jobs/([a-f0-9]{32})(?:/(poll|cancel|retry|redownload|upscale-chain|workflow-done))?", path)
        if match:
            job = self.find(match[1])
            if method == "DELETE" and not match[2]:
                self.remove(job)
                self.save("jobs", self.jobs)
                return {"ok": True}
            if method == "POST":
                if match[2] == "retry":
                    return self.retry(job, body)
                if match[2] == "redownload":
                    return self.redownload(job)
                if match[2] == "poll":
                    return self.poll(job)
                if match[2] == "cancel":
                    return self.cancel(job)
                if match[2] == "upscale-chain":
                    return self.upscale_chain(job, body)
                if match[2] == "workflow-done":
                    job.pop("workflow", None)
                    self.save("jobs", self.jobs)
                    return self.public_job(job)
        if path == "/api/voices" and method == "POST":
            return self.voice_item(body)
        voice_match = re.fullmatch(r"/api/voices/([a-f0-9]{32})", path)
        if voice_match and method in {"PUT", "DELETE"}:
            return self.voice_item(body, voice_match[1], method == "DELETE")
        if path == "/api/characters/groups" and method in {"POST", "DELETE"}:
            return self.character_group(body, method == "DELETE")
        if path == "/api/characters/items" and method == "POST":
            return self.character_item(body)
        match = re.fullmatch(r"/api/characters/items/([a-f0-9]{32})", path)
        if match and method in {"PUT", "DELETE"}:
            return self.character_item(body, match[1], method == "DELETE")
        if path == "/api/library/folders" and method == "POST":
            return self.library_folder(body)
        match = re.fullmatch(r"/api/library/folders/([a-f0-9]{32})", path)
        if match and method in {"PUT", "DELETE"}:
            return self.library_folder(body, match[1], method == "DELETE")
        if path == "/api/library/items" and method == "POST":
            return self.library_item(body)
        match = re.fullmatch(r"/api/library/items/([a-f0-9]{32})", path)
        if match and method in {"PUT", "DELETE"}:
            return self.library_item(body, match[1], method == "DELETE")
        raise Error("接口不存在", 404)


class Handler(BaseHTTPRequestHandler):
    server_version = "PrismDesktop"
    sys_version = ""
    timeout = 180

    def log_message(self, *args):
        # Request paths, headers, errors and upstream responses are not logged.
        pass

    def end_headers(self):
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        self.send_header("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'; img-src 'self' blob: data:; media-src 'self' blob: data:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
        super().end_headers()

    def guard(self):
        port = self.server.actual_port
        allowed = {f"127.0.0.1:{port}", f"localhost:{port}"}
        if port == 80:
            allowed |= {"127.0.0.1", "localhost"}
        host = self.headers.get("Host", "")
        require(len(self.headers.get_all("Host", [])) == 1 and host.lower() in allowed,
                "仅允许本机访问", 403)
        origins = self.headers.get_all("Origin", [])
        require(not origins or (len(origins) == 1 and origins[0] == "http://"+host),
                "拒绝跨站请求", 403)
        require(self.headers.get("Sec-Fetch-Site") not in {"cross-site", "same-site"},
                "拒绝跨站请求", 403)

    def json_reply(self, value, status=200):
        raw = pack_json(value)
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(raw)

    def body(self):
        require(not self.headers.get("Transfer-Encoding"), "不支持分块上传")
        require(len(self.headers.get_all("Content-Length", [])) <= 1, "请求格式无效")
        length = int(self.headers.get("Content-Length", "0"))
        require(0 <= length <= MAX_BODY, "上传内容过大", 413)
        if length or self.headers.get("Content-Type"):
            require(self.headers.get_content_type() == "application/json", "仅接受 JSON 请求", 415)
        if not length:
            return {}
        data = json.loads(self.rfile.read(length))
        require(isinstance(data, dict))
        return data

    def file_reply(self, path, mime, ranges=False):
        require(path.is_file() and not path.is_symlink(), "文件不存在", 404)
        with path.open("rb") as stream:
            size = os.fstat(stream.fileno()).st_size
            start, end, status = 0, size-1, 200
            requested = self.headers.get("Range") if ranges else None
            if requested:
                m = re.fullmatch(r"bytes=(\d*)-(\d*)", requested)
                try:
                    require(m and (m[1] or m[2]))
                    if m[1]:
                        start, end = int(m[1]), min(end, int(m[2])) if m[2] else end
                    else:
                        start = max(0, size-int(m[2]))
                    require(0 <= start <= end < size)
                except (Error, ValueError):
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                status = 206
            self.send_response(status)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(end-start+1))
            if ranges:
                self.send_header("Accept-Ranges", "bytes")
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.end_headers()
            if self.command == "HEAD":
                return
            stream.seek(start)
            remaining = end-start+1
            while remaining:
                chunk = stream.read(min(65536, remaining))
                if not chunk:
                    break
                self.wfile.write(chunk)
                remaining -= len(chunk)

    def handle_request(self):
        try:
            self.guard()
            path = urllib.parse.urlsplit(self.path).path
            store = self.server.store
            inline_file = re.fullmatch(r"/api/extract/inline/([a-f0-9]{32})/file", path)
            if inline_file and self.command == "GET":
                with store.lock:
                    session = store.inline_extracts.get(inline_file[1])
                    require(session and session["status"] == "completed", "视频尚未就绪或已过期", 404)
                try:
                    self.file_reply(session["_path"], "video/mp4")
                finally:
                    with store.lock:
                        store.inline_unlink(session)
                return
            if path.startswith("/api/"):
                body = self.body() if self.command in {"POST","PUT","DELETE"} else {}
                if path.startswith(("/api/local/asr/", "/api/local/polish/", "/api/local/voice-pack/")):
                    # Model I/O and inference have their own locks. Keep status,
                    # cancellation, and the rest of the workbench responsive.
                    result = store.dispatch(self.command, path, body)
                    with store.lock:
                        result = store.scrub(result)
                elif self.command == "POST" and path == "/api/media/refresh":
                    # The request thread may wait on the gateway, but never hold the
                    # store lock over network I/O or block the local workbench.
                    result = store.refresh("media", body.get("force") is True)
                    with store.lock:
                        result = store.scrub(result)
                elif self.command == "POST" and re.fullmatch(r"/api/jobs/[a-f0-9]{32}/(poll|redownload)", path):
                    with store.lock:
                        job = store.find(path.split("/")[3])
                    result = store.scrub(store.redownload(job) if path.endswith("/redownload") else store.poll(job))
                else:
                    with store.lock:
                        result = store.scrub(store.dispatch(self.command, path, body))
                        if path == "/api/state" and self.server.native:
                            result["nativeDesktop"] = True
                self.json_reply(result, 202 if path == "/api/extract/inline" or isinstance(result, dict) and result.get("status") == "uploading"
                                and not path.endswith("/poll") else 200)
                return
            require(self.command in {"GET","HEAD"}, "接口不存在", 404)
            m = re.fullmatch(r"/media/(artifacts|references|characters|voices|library)/([^/]+)", path)
            if m:
                name = media_name(m[2])
                p = store.home/m[1]/name
                mime = next((k for k, v in MIME_EXT.items() if v == p.suffix.lower()), None)
                # The extension is server-generated. For ambiguous webm files look up metadata.
                if m[1] == "library":
                    with store.lock:
                        p = store.local_media_file("library", name)
                        mime = next((i.get("mime") for i in store.library["items"] if i.get("filename") == name), None)
                    require(mime in MIME_EXT and MIME_EXT[mime] == p.suffix.lower(), "文件格式无效", 404)
                elif p.suffix == ".webm":
                    for j in store.jobs:
                        for a in j.get("artifacts", [])+j.get("references", []):
                            if a.get("filename") == name:
                                mime = a["mime"]
                if m[1] == "voices":
                    mime = next((v["mime"] for v in store.voices if v["filename"] == name), None)
                    require(audio_mime(mime), "文件格式无效", 404)
                require(mime, "文件格式无效", 404)
                self.file_reply(p, mime, True)
                return
            name = path.removeprefix("/") or "index.html"
            if name in {"vendor/katex/katex.min.js", "vendor/katex/katex.min.css", "vendor/katex/LICENSE"} or re.fullmatch(r"vendor/katex/fonts/KaTeX_[A-Za-z0-9-]+\.woff2", name):
                require(self.command in {"GET", "HEAD"}, "请求方法无效", 405)
                mime = {".js": "application/javascript; charset=utf-8", ".css": "text/css; charset=utf-8",
                        ".woff2": "font/woff2", "": "text/plain; charset=utf-8"}[Path(name).suffix]
                self.file_reply(STATIC/name, mime)
                return
            require(name in {"index.html","styles.css","app.js","audio-worklet.js","manifest.json","icon.svg","icon-192.png","icon-512.png","sw.js"},
                    "页面不存在", 404)
            content_types = {".html":"text/html; charset=utf-8", ".js":"text/javascript; charset=utf-8",
                             ".css":"text/css; charset=utf-8", ".json":"application/manifest+json",
                             ".svg":"image/svg+xml", ".png":"image/png"}
            self.file_reply(STATIC/name, "application/javascript; charset=utf-8" if name == "audio-worklet.js" else content_types[Path(name).suffix])
        except Error as exc:
            self.json_reply({"error": self.server.store.scrub(str(exc))}, exc.status)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except (ValueError, TypeError, KeyError, AttributeError, OverflowError):
            self.json_reply({"error": "请求格式无效，请检查输入"}, 400)
        except Exception:
            self.json_reply({"error": "本地处理失败，请检查存储和连接后重试"}, 500)

    do_GET = do_HEAD = do_POST = do_PUT = do_DELETE = handle_request


class DesktopServer(ThreadingHTTPServer):
    def __init__(self, address, home=None, transport=exchange, *, native=False):
        require(address[0] == "127.0.0.1", "仅允许绑定 127.0.0.1")
        self.store = Store(home if home is not None else data_home(), transport)
        self.native = native
        super().__init__(address, Handler)
        self.actual_port = self.server_address[1]

    def server_close(self):
        self.store.close_inline()
        self.store.streaming.close()
        self.store.polish.close()
        self.store.asr.close()
        super().server_close()


def data_home():
    return Path(os.environ.get("PRISM_DESKTOP_HOME", Path.home()/".prism-task-desktop")).expanduser()


def make_server(home, port=8787, host="127.0.0.1", transport=exchange):
    return DesktopServer((host, port), home, transport)


def main():
    parser = argparse.ArgumentParser(description="Prism Task Desktop")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--no-open", action="store_true")
    args = parser.parse_args()
    if args.host != "127.0.0.1":
        parser.error("仅允许绑定 127.0.0.1")
    try:
        with make_server(data_home(), args.port, args.host) as server:
            url = f"http://127.0.0.1:{server.server_port}"
            print("Prism Task Desktop: "+url, flush=True)
            if not args.no_open:
                threading.Thread(target=webbrowser.open, args=(url,), daemon=True).start()
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
    except OSError:
        parser.exit(1, "无法启动本机服务，请检查端口与数据目录。\n")


if __name__ == "__main__":
    main()
