"""Pinned, offline SenseVoice model lifecycle and CPU transcription."""
import array
import hashlib
import io
import json
import math
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import wave
import uuid
from dataclasses import dataclass, field

MODEL_NAME = "SenseVoice-Small (INT8)"
MODEL_URL = "https://modelscope.cn/models/WEAAEW/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/master/"
# Same immutable file sizes and SHA-256 digests as the Android engine.
MODEL_FILES = (
    ("tokens.txt", 315894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
    ("model.int8.onnx", 239233841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
)
MARKER = ".verified"
RATE = 16000
MAX_SECONDS = 120
AUDIO_FORMATS = {
    "audio/wav": "wav", "audio/x-wav": "wav", "audio/mpeg": "mp3", "audio/mp3": "mp3",
    "audio/mp4": "mov", "audio/m4a": "mov", "audio/x-m4a": "mov", "audio/aac": "aac",
    "audio/ogg": "ogg", "audio/flac": "flac", "audio/amr": "amr", "audio/webm": "matroska",
}


class AsrError(Exception):
    """Safe, user-facing local error (never exposes paths or CDN query strings)."""


class _Cancelled(Exception):
    pass


def native_available() -> bool:
    try:
        import sherpa_onnx
        return callable(sherpa_onnx.OfflineRecognizer.from_sense_voice)
    except Exception:
        return False


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def _open_model(url, cancelled):
    """Separate unauthenticated HTTPS client; at most five CDN redirects."""
    opener = urllib.request.build_opener(_NoRedirect())
    for _ in range(6):
        if cancelled.is_set():
            raise _Cancelled()
        parsed = urllib.parse.urlsplit(url)
        if parsed.scheme != "https" or not parsed.hostname or parsed.username is not None or parsed.password is not None:
            raise AsrError("模型下载地址无效")
        request = urllib.request.Request(url, headers={"Accept-Encoding": "identity"})
        try:
            response = opener.open(request, timeout=15)
            if response.status == 200:
                return response
            response.close()
            raise AsrError("模型下载服务暂不可用")
        except urllib.error.HTTPError as exc:
            location = exc.headers.get("Location")
            code = exc.code
            exc.close()
            if code not in {301, 302, 303, 307, 308} or not location:
                raise AsrError("模型下载服务暂不可用") from None
            url = urllib.parse.urljoin(url, location)
    raise AsrError("模型下载重定向次数过多")


def _pcm16_wav(data):
    """Return PCM samples for exactly the recognizer format, else request conversion."""
    try:
        with wave.open(io.BytesIO(data), "rb") as wav:
            if wav.getnframes() > wav.getframerate() * MAX_SECONDS:
                raise AsrError("音频不能超过 120 秒")
            if (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) != (RATE, 1, 2):
                return None
            raw = wav.readframes(wav.getnframes())
            if not raw or len(raw) != wav.getnframes() * 2:
                raise AsrError("音频为空或不完整")
    except (wave.Error, EOFError):
        return None
    samples = array.array("h", raw)
    if sys.byteorder != "little":
        samples.byteswap()
    return [sample / 32768.0 for sample in samples]


class PinnedModelManager:
    def __init__(self, model_dir):
        self.model_dir = Path(model_dir)
        self._lock = threading.RLock()  # status/progress only, never held during I/O
        self._operation = threading.RLock()  # serialize inference and model lifecycle
        self._cancel = threading.Event()
        self._thread = None
        self._downloading = False
        self._bytes = 0
        self._error = ""
        self._recognizer = None
        self._verified_signature = None
        self._invalid_signature = None

    @property
    def files(self):
        return MODEL_FILES

    @property
    def url(self):
        return MODEL_URL

    @property
    def model_name(self):
        return MODEL_NAME

    def native_available(self):
        return native_available()

    def _signature(self):
        try:
            result = []
            for name, size, _ in self.files:
                p = self.model_dir / name
                stat = p.stat()
                if not p.is_file() or p.is_symlink() or stat.st_size != size:
                    return None
                result.append((stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns, stat.st_ino))
            return tuple(result)
        except OSError:
            return None

    def _marker_data(self, signature):
        return {"version": 1, "files": {
            name: {"sha256": digest, "stat": dict(zip(("size", "mtime_ns", "ctime_ns", "ino"), stat))}
            for (name, _, digest), stat in zip(self.files, signature)
        }}

    def _marker_matches(self, signature):
        if signature is None:
            return False
        try:
            marker = self.model_dir / MARKER
            return (not marker.is_symlink() and
                    json.loads(marker.read_text(encoding="utf-8")) == self._marker_data(signature))
        except (OSError, ValueError, RecursionError):
            return False

    def _write_marker(self, signature):
        marker = self.model_dir / MARKER
        part = marker.with_suffix(".part")
        part.unlink(missing_ok=True)
        with part.open("x", encoding="utf-8") as output:
            json.dump(self._marker_data(signature), output)
            output.flush()
            os.fsync(output.fileno())
        os.replace(part, marker)

    def status(self):
        with self._lock:
            total = sum(size for _, size, _ in self.files)
            signature = self._signature()
            downloaded = not self._downloading and signature is not None and signature != self._invalid_signature
            count = total if downloaded else self._bytes if self._downloading else 0
            return dict(nativeAvailable=self.native_available(), downloaded=downloaded,
                        downloading=self._downloading, cancelling=self._downloading and self._cancel.is_set(),
                        progress=round(100 * count / total, 2),
                        downloadedBytes=count, totalBytes=total, error=self._error, modelName=self.model_name)

    def _check_cancel(self):
        if self._cancel.is_set():
            raise _Cancelled()

    def _file_verified(self, entry, cancellable=False):
        name, size, expected = entry
        path = self.model_dir / name
        if not path.is_file() or path.is_symlink() or path.stat().st_size != size:
            return False
        before = path.stat()
        digest = hashlib.sha256()
        with path.open("rb") as f:
            while chunk := f.read(1024 * 1024):
                if cancellable:
                    self._check_cancel()
                digest.update(chunk)
        after = path.stat()
        return (digest.hexdigest() == expected and not path.is_symlink() and
                (before.st_size, before.st_mtime_ns, before.st_ctime_ns, before.st_ino) ==
                (after.st_size, after.st_mtime_ns, after.st_ctime_ns, after.st_ino))

    def start_download(self):
        if not self.native_available():
            raise AsrError("离线语音引擎不可用，请检查应用安装")
        with self._operation, self._lock:
            if self._downloading or self._marker_matches(self._signature()):
                return self.status()
            self._recognizer = self._verified_signature = None
            self._invalid_signature = None
            self._cancel.clear()
            self._bytes = 0
            self._error = ""
            self._downloading = True
            self._thread = threading.Thread(target=self._download_worker, daemon=True, name="model-download")
            self._thread.start()
            return self.status()

    def _download_file(self, entry, completed):
        name, size, expected = entry
        part = self.model_dir / (name + ".part")
        part.unlink(missing_ok=True)
        digest = hashlib.sha256()
        count = 0
        with _open_model(self.url + name, self._cancel) as response, part.open("xb") as output:
            length = response.headers.get("Content-Length")
            if length is not None and int(length) != size:
                raise AsrError("模型文件大小异常")
            read = getattr(response, "read1", response.read)
            while chunk := read(65536):
                self._check_cancel()
                count += len(chunk)
                if count > size:
                    raise AsrError("模型文件大小异常")
                digest.update(chunk)
                output.write(chunk)
                with self._lock:
                    self._bytes = completed + count
            self._check_cancel()
            if count != size or digest.hexdigest() != expected:
                raise AsrError("模型文件 SHA-256 校验失败，请重新下载")
            output.flush()
            os.fsync(output.fileno())
        self._check_cancel()
        os.replace(part, self.model_dir / name)

    def _download_worker(self):
        error = ""
        marker = self.model_dir / MARKER
        try:
            self.model_dir.mkdir(parents=True, exist_ok=True)
            marker.unlink(missing_ok=True)
            completed = 0
            verified = []
            for entry in self.files:
                self._check_cancel()
                if not self._file_verified(entry, cancellable=True):
                    self._download_file(entry, completed)
                stat = (self.model_dir / entry[0]).stat()
                verified.append((stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns, stat.st_ino))
                completed += entry[1]
                with self._lock:
                    self._bytes = completed
            self._check_cancel()
            signature = self._signature()
            if signature is None or signature != tuple(verified):
                raise AsrError("模型校验失败，请重新下载")
            with self._lock:
                self._check_cancel()
                self._write_marker(signature)
        except _Cancelled:
            error = "模型下载已取消"
        except AsrError as exc:
            error = "模型下载已取消" if self._cancel.is_set() else str(exc)
        except Exception:
            error = "模型下载已取消" if self._cancel.is_set() else "模型下载或校验失败，请检查网络和存储后重试"
        finally:
            try:
                for name, _, _ in self.files:
                    (self.model_dir / (name + ".part")).unlink(missing_ok=True)
                marker.with_suffix(".part").unlink(missing_ok=True)
            except OSError:
                error = "无法清理临时模型文件，请检查存储权限"
            with self._lock:
                if error:
                    self._bytes = 0
                    self._invalid_signature = self._signature()
                self._error = error
                self._downloading = False

    def cancel_download(self):
        with self._lock:
            if self._downloading:
                self._cancel.set()
            return self.status()

    def close(self):
        """Allow the worker to remove partial files before a graceful shutdown."""
        with self._operation:
            self.cancel_download()
            if self._thread is not None:
                self._thread.join()

    def delete_model(self):
        with self._operation:
            self.close()
            self._recognizer = self._verified_signature = None
            self._invalid_signature = None
            with self._lock:
                if self.model_dir.exists():
                    shutil.rmtree(self.model_dir)
                self._bytes = 0
                self._error = ""
                return self.status()

    def verify_ready(self):
        signature = self._signature()
        if self._downloading or signature is None:
            raise AsrError("请先下载并校验离线模型")
        if signature != self._verified_signature:
            self._recognizer = self._verified_signature = None
        if not self._marker_matches(signature):
            if not all(self._file_verified(entry) for entry in self.files) or signature != self._signature():
                (self.model_dir / MARKER).unlink(missing_ok=True)
                self._recognizer = self._verified_signature = None
                self._invalid_signature = signature
                raise AsrError("模型校验失败，请重新下载")
            self._write_marker(signature)
        self._verified_signature = signature
        self._invalid_signature = None


def validate_language(language):
    if language not in ("zh", "auto"):
        raise AsrError("语音识别语言无效")
    return language


class LocalAsrManager(PinnedModelManager):
    def __init__(self, data_dir, ffmpeg_resolver):
        super().__init__(Path(data_dir) / "asr" / "sensevoice-small-int8")
        self.ffmpeg_resolver = ffmpeg_resolver

    def _samples(self, data, mime):
        if mime not in AUDIO_FORMATS or not data or len(data) > 48 * 1024 * 1024:
            raise AsrError("音频格式无效或文件过大")
        samples = _pcm16_wav(data) if AUDIO_FORMATS[mime] == "wav" else None
        if samples is not None:
            return samples
        ffmpeg = self.ffmpeg_resolver()
        if not ffmpeg:
            raise AsrError("本机音频转换组件不可用")
        with tempfile.TemporaryDirectory(prefix="prism-asr-") as temp:
            inp, out = Path(temp) / "input", Path(temp) / "output.wav"
            inp.write_bytes(data)
            # Decode slightly beyond the limit so long audio is rejected, not silently truncated.
            cmd = [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "file,pipe",
                   "-f", AUDIO_FORMATS[mime], "-i", str(inp), "-map", "0:a:0", "-vn", "-t", str(MAX_SECONDS + 0.1),
                   "-ac", "1", "-ar", str(RATE), "-c:a", "pcm_s16le", "-f", "wav", str(out)]
            try:
                subprocess.run(cmd, check=True, timeout=90, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                               creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
                samples = _pcm16_wav(out.read_bytes())
            except (OSError, subprocess.SubprocessError):
                raise AsrError("音频转换失败，请检查文件格式") from None
            if samples is None:
                raise AsrError("音频转换失败，请检查文件格式")
            return samples

    def transcribe_bytes(self, data: bytes, mime: str, language="zh") -> dict:
        started = time.perf_counter()
        with self._operation:
            if not native_available():
                raise AsrError("离线语音引擎不可用，请检查应用安装")
            self.verify_ready()
            samples = self._samples(data, mime)
            text = self.transcribe_samples(samples, language)
        return dict(text=text, seconds=round(time.perf_counter() - started, 3), engine="sensevoice-small-int8")

    def recognizer(self, language="zh"):
        validate_language(language)
        with self._operation:
            self.verify_ready()
            try:
                if self._recognizer is None:
                    self._recognizer = {}
                if language not in self._recognizer:
                    import sherpa_onnx
                    self._recognizer[language] = sherpa_onnx.OfflineRecognizer.from_sense_voice(
                        model=str(self.model_dir / "model.int8.onnx"), tokens=str(self.model_dir / "tokens.txt"),
                        language=language, use_itn=True, num_threads=min(4, os.cpu_count() or 2), provider="cpu")
                return self._recognizer[language]
            except Exception:
                raise AsrError("离线语音识别失败，请检查模型和音频") from None

    def transcribe_samples(self, samples, language="zh"):
        with self._operation:
            recognizer = self.recognizer(language)
            try:
                stream = recognizer.create_stream()
                stream.accept_waveform(RATE, samples)
                recognizer.decode_stream(stream)
                text = stream.result.text.strip()
            except Exception:
                raise AsrError("离线语音识别失败，请检查模型和音频") from None
            return text


# Official upstream Hugging Face mirror, pinned commit and LFS SHA-256.
STREAMING_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/98590b7ed6443e77b714204da2757d75e1a642f4/"
STREAMING_FILES = (
    ("tokens.txt", 56317, "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3"),
    ("encoder-epoch-99-avg-1.int8.onnx", 181895032, "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b"),
    ("decoder-epoch-99-avg-1.onnx", 13876452, "2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d"),
    ("joiner-epoch-99-avg-1.int8.onnx", 3228404, "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0"),
)


def streaming_native_available():
    try:
        import sherpa_onnx
        return callable(sherpa_onnx.OnlineRecognizer.from_transducer)
    except Exception:
        return False


class StreamingModel(PinnedModelManager):
    files = STREAMING_FILES
    url = STREAMING_URL
    model_name = "Zipformer ZH-EN (INT8)"
    native_available = staticmethod(streaming_native_available)

    def __init__(self, data_dir):
        super().__init__(Path(data_dir) / "asr" / "zipformer-bilingual-zh-en")

    def recognizer(self):
        with self._operation:
            self.verify_ready()
            if self._recognizer is None:
                import sherpa_onnx
                self._recognizer = sherpa_onnx.OnlineRecognizer.from_transducer(
                    tokens=str(self.model_dir / self.files[0][0]),
                    encoder=str(self.model_dir / self.files[1][0]),
                    decoder=str(self.model_dir / self.files[2][0]),
                    joiner=str(self.model_dir / self.files[3][0]),
                    num_threads=min(4, os.cpu_count() or 2), provider="cpu",
                    enable_endpoint_detection=True, rule1_min_trailing_silence=2.4,
                    rule2_min_trailing_silence=0.75, rule3_min_utterance_length=15)
            return self._recognizer


def pcm_samples(raw):
    samples = array.array("h", raw)
    if sys.byteorder != "little":
        samples.byteswap()
    return [sample / 32768.0 for sample in samples]


FRAME_SAMPLES = RATE // 50  # 20 ms


def speech_frames(samples):
    """Yield frame bounds, peak and active sample count (amplitude or RMS)."""
    for start in range(0, len(samples), FRAME_SAMPLES):
        frame = samples[start:start + FRAME_SAMPLES]
        peak = max(map(abs, frame))
        active = (len(frame) if sum(x * x for x in frame) >= len(frame) * .008 ** 2
                  else sum(abs(x) >= .010 for x in frame))
        yield start, start + len(frame), peak, active


def speech_activity(samples):
    peak = active = 0
    for _, _, frame_peak, count in speech_frames(samples):
        peak = max(peak, frame_peak)
        active += count
    return peak, active


def prepare_speech(samples):
    """Trim inactive edges, keeping 150 ms of context; boost quiet speech uniformly."""
    first, last, peak = None, 0, 0
    for start, end, frame_peak, count in speech_frames(samples):
        peak = max(peak, frame_peak)
        if count or frame_peak >= .015:
            first = start if first is None else first
            last = end
    if first is None:
        return samples
    margin = int(RATE * .15)
    samples = samples[max(0, first - margin):last + margin]
    if .015 <= peak <= .25:
        gain = min(8., .6 / peak)
        samples = [sample * gain for sample in samples]
    return samples


def join_text(left, right):
    if not left or not right:
        return left + right
    # Preserve word boundaries in bilingual English without adding CJK spacing.
    space = " " if left[-1].isascii() and right[0].isascii() and right[0].isalnum() else ""
    return left + space + right


@dataclass
class _Session:
    recognizer: object = None
    stream: object = None
    language: str = "zh"
    pcm: bytearray = field(default_factory=bytearray)
    committed: str = ""
    partial: str = ""
    last_preview: int = 0
    silence: int = 0
    peak: float = 0.
    active_samples: int = 0
    touched: float = field(default_factory=time.monotonic)
    total: int = 0

    @property
    def mode(self):
        return "zipformer+sensevoice" if self.recognizer else "sensevoice-rolling"

    @property
    def speech_detected(self):
        return self.active_samples >= RATE * .12 or self.peak >= .015 or bool(self.partial)


class StreamingSessionManager:
    """Serialize native calls; keep only the current segment's audio in RAM."""
    def __init__(self, data_dir, sensevoice):
        self.sensevoice = sensevoice
        self.model = StreamingModel(data_dir)
        self._lock = threading.RLock()
        self._sessions = {}
        self._stop = threading.Event()
        self._warm_lock = threading.Lock()
        self._warm_thread = None
        self._warm_language = None
        self._warm_pending = None
        self._reaper = threading.Thread(target=self._reap, daemon=True)
        self._reaper.start()

    def _expire(self):
        now = time.monotonic()
        for sid in list(self._sessions):
            if now - self._sessions[sid].touched >= 180:
                del self._sessions[sid]

    def _reap(self):
        while not self._stop.wait(15):
            with self._lock:
                self._expire()

    def warmup(self, language="zh"):
        """Start a best-effort preload without holding the session/inference lock."""
        validate_language(language)
        with self._warm_lock:
            if self._stop.is_set():
                return {"warming": False}
            if self._warm_thread is None or not self._warm_thread.is_alive():
                self._warm_language = language
                self._warm_thread = threading.Thread(target=self._warm_models, args=(language,),
                                                     daemon=True, name="asr-warmup")
                self._warm_thread.start()
            else:
                self._warm_pending = language if language != self._warm_language else None
            return {"warming": True}

    def _warm_models(self, language):
        while not self._stop.is_set():
            for model, args in ((self.model, ()), (self.sensevoice, (language,))):
                if self._stop.is_set():
                    return
                try:
                    if model.status()["downloaded"] and model.native_available():
                        model.recognizer(*args)
                except Exception:
                    # The normal start/finalize path reports errors and can retry.
                    pass
            with self._warm_lock:
                language, self._warm_pending = self._warm_pending, None
                self._warm_language = language
                if language is None:
                    self._warm_thread = None
                    return

    def start_session(self, language="zh"):
        validate_language(language)
        with self._lock:
            self._expire()
            if self._stop.is_set() or len(self._sessions) >= 4:
                raise AsrError("语音会话不可用，请稍后重试")
            rec = None
            if self.model.status()["downloaded"] and self.model.native_available():
                try:
                    rec = self.model.recognizer()
                except Exception:
                    if not self.sensevoice.status()["downloaded"]:
                        raise AsrError("流式语音模型加载失败") from None
            if rec is None and not self.sensevoice.status()["downloaded"]:
                raise AsrError("请先下载离线语音识别模型")
            sid = uuid.uuid4().hex
            self._sessions[sid] = _Session(rec, rec.create_stream() if rec else None, language)
            return sid

    def _get(self, sid):
        self._expire()
        session = self._sessions.get(sid)
        if session is None:
            raise AsrError("语音会话已结束，请重新开始")
        session.touched = time.monotonic()
        return session

    @staticmethod
    def _decode(session):
        rec, stream = session.recognizer, session.stream
        while rec.is_ready(stream):
            rec.decode_stream(stream)
        # Zipformer still consumes silence for endpoint detection; do not expose
        # a decoder hallucination from a segment without acoustic activity.
        session.partial = rec.get_result(stream).strip() if session.speech_detected else ""

    @staticmethod
    def _reset_segment(s):
        s.pcm.clear()
        s.partial = ""
        s.last_preview = s.silence = 0
        s.peak = 0.
        s.active_samples = 0
        if s.recognizer:
            s.stream = s.recognizer.create_stream()

    def _finalize(self, s):
        if not s.pcm:
            return
        if s.speech_detected:
            text = s.partial
            if self.sensevoice.status()["downloaded"]:
                try:
                    text = self.sensevoice.transcribe_samples(prepare_speech(pcm_samples(s.pcm)), s.language) or text
                except AsrError:
                    if not s.recognizer:
                        raise
            s.committed = join_text(s.committed, text)
        self._reset_segment(s)

    def feed_chunk(self, sessionId, pcm16_bytes):
        if not pcm16_bytes or len(pcm16_bytes) % 2 or len(pcm16_bytes) > RATE * 2 * 2:
            raise AsrError("PCM 音频块无效")
        with self._lock:
            s = self._get(sessionId)
            s.pcm.extend(pcm16_bytes)
            s.total += len(pcm16_bytes)
            samples = pcm_samples(pcm16_bytes)
            peak, active = speech_activity(samples)
            s.peak = max(s.peak, peak)
            s.active_samples += active
            endpoint = False
            if s.recognizer:
                s.stream.accept_waveform(RATE, samples)
                self._decode(s)
                endpoint = s.recognizer.is_endpoint(s.stream)
            else:
                s.silence = s.silence + len(samples) if not active and peak < .015 else 0
                endpoint = s.silence >= RATE * (.75 if s.speech_detected else 2.4)
                if not endpoint and s.speech_detected and (active or peak >= .015) and len(s.pcm) - s.last_preview >= RATE * 2 * .6:
                    s.partial = self.sensevoice.transcribe_samples(prepare_speech(pcm_samples(s.pcm)), s.language)
                    s.last_preview = len(s.pcm)
            endpoint = endpoint or len(s.pcm) >= RATE * 2 * 15
            if endpoint:
                self._finalize(s)
            return dict(committedText=s.committed, partialText=s.partial,
                        text=join_text(s.committed, s.partial), segmentFinalized=endpoint, mode=s.mode,
                        peak=peak, speechDetected=bool(active or peak >= .015))

    def finish_session(self, sessionId):
        from local_polish import rule_clean
        started = time.perf_counter()
        with self._lock:
            s = self._get(sessionId)
            try:
                if s.recognizer and s.pcm and s.speech_detected:
                    s.stream.accept_waveform(RATE, [0.] * (RATE // 2))
                    s.stream.input_finished()
                    self._decode(s)
                self._finalize(s)
                return dict(rawText=s.committed, ruleCleanedText=rule_clean(s.committed),
                            seconds=round(time.perf_counter() - started, 3), mode=s.mode)
            finally:
                self._sessions.pop(sessionId, None)

    def cancel_session(self, sessionId):
        with self._lock:
            self._sessions.pop(sessionId, None)
        return {"ok": True}

    def delete_model(self):
        with self._lock:
            if any(s.recognizer for s in self._sessions.values()):
                raise AsrError("请先结束正在进行的语音输入")
            return self.model.delete_model()

    def close(self):
        self._stop.set()
        self._reaper.join()
        with self._warm_lock:
            worker = self._warm_thread
        if worker is not None:
            worker.join()
        with self._lock:
            self._sessions.clear()
            self.model.close()
