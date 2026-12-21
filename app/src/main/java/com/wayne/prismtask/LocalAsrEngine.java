package com.wayne.prismtask;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetManager;
import android.os.*;
import android.speech.*;
import androidx.annotation.RequiresPermission;
import java.io.*;
import java.net.*;
import javax.net.ssl.HttpsURLConnection;
import java.nio.file.*;
import java.security.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;

/** Offline SenseVoice model lifecycle, optional sherpa JNI, and explicitly enabled remote fallback. */
public final class LocalAsrEngine {
  private static final String REPO = "https://modelscope.cn/models/WEAAEW/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/master/";
  private record ModelFile(String name, long size, String sha256) {}
  private static final List<ModelFile> MODEL = List.of(
      new ModelFile("model.int8.onnx", 239233841, "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
      new ModelFile("tokens.txt", 315894, "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"));
  public interface ProgressListener { void progress(long bytes, long totalBytes); }
  public interface RemoteProvider { Remote get() throws Exception; }
  public record Remote(MediaApi api, File cache) {}
  private final Context context;
  private final File dir;
  private final RemoteProvider remote;
  private final Object modelLock = new Object();
  private final AtomicBoolean cancelled = new AtomicBoolean();
  private volatile HttpsURLConnection downloadConnection;
  private volatile boolean downloading, remoteAllowed;

  public LocalAsrEngine(Context context) { this(context, null); }
  public LocalAsrEngine(Context context, RemoteProvider remote) {
    this.context = context.getApplicationContext();
    this.dir = new File(context.getFilesDir(), "asr/sensevoice-small-int8");
    this.remote = remote;
  }
  public boolean nativeAvailable() {
    try { Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer"); return true; }
    catch (ClassNotFoundException | LinkageError e) { return false; }
  }
  /** Network transcription must be explicitly opted into by the UI. */
  public void setRemoteAllowed(boolean allowed) { remoteAllowed = allowed; }
  public boolean isModelDownloaded() {
    if (downloading) return false;
    for (ModelFile f : MODEL) if (new File(dir, f.name()).length() != f.size()) return false;
    return new File(dir, ".verified-v1").isFile();
  }
  public boolean isDownloading() { return downloading; }

  /** Blocking; progress is delivered on the calling worker. SHA-256 is pinned, never fetched at runtime. */
  public void downloadModel(ProgressListener listener) throws IOException {
    synchronized (modelLock) {
      if (downloading) throw new IOException("模型正在下载");
      downloading = true;
      cancelled.set(false);
      try {
        Files.createDirectories(dir.toPath());
        Files.deleteIfExists(new File(dir, ".verified-v1").toPath());
        long total = MODEL.stream().mapToLong(ModelFile::size).sum(), completed = 0;
        for (ModelFile f : MODEL) {
          if (cancelled.get()) throw new IOException("模型下载已取消");
          File dest = new File(dir, f.name());
          if (!verified(dest, f)) download(f, dest, completed, total, listener);
          completed += f.size();
          if (listener != null) listener.progress(completed, total);
        }
        if (cancelled.get()) throw new IOException("模型下载已取消");
        Files.write(new File(dir, ".verified-v1").toPath(), new byte[]{1});
      } finally { downloading = false; }
    }
  }

  public void cancelDownload() {
    cancelled.set(true);
    HttpsURLConnection c = downloadConnection;
    if (c != null) c.disconnect();
  }
  public void deleteModel() throws IOException {
    cancelDownload();
    synchronized (modelLock) {
      Files.deleteIfExists(new File(dir, ".verified-v1").toPath());
      for (ModelFile f : MODEL) {
        Files.deleteIfExists(new File(dir, f.name()).toPath());
        Files.deleteIfExists(new File(dir, f.name() + ".part").toPath());
      }
    }
  }

  private static MessageDigest digest() {
    try { return MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
  }
  private static String hex(byte[] data) {
    StringBuilder s = new StringBuilder();
    for (byte b : data) s.append(String.format(Locale.ROOT, "%02x", b & 255));
    return s.toString();
  }
  private boolean verified(File dest, ModelFile f) throws IOException {
    if (!dest.isFile() || dest.length() != f.size()) return false;
    MessageDigest hash = digest();
    try (InputStream in = new FileInputStream(dest)) {
      byte[] buf = new byte[65536];
      int n;
      while ((n = in.read(buf)) != -1) {
        if (cancelled.get() && downloading) throw new IOException("模型下载已取消");
        hash.update(buf, 0, n);
      }
    }
    return hex(hash.digest()).equals(f.sha256());
  }
  private void download(ModelFile f, File dest, long completed, long total, ProgressListener listener) throws IOException {
    File part = new File(dir, f.name() + ".part");
    HttpsURLConnection c = null;
    try {
      // ModelScope resolve endpoints can redirect to a CDN. No bearer token is ever sent.
      URI url = URI.create(REPO + f.name());
      for (int attempts = 0;; attempts++) {
        if (cancelled.get()) throw new IOException("模型下载已取消");
        if (!"https".equals(url.getScheme()) || url.getHost() == null || url.getUserInfo() != null || attempts > 5)
          throw new IOException("模型下载地址无效");
        c = (HttpsURLConnection) url.toURL().openConnection();
        downloadConnection = c;
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(45000);
        c.setRequestProperty("Accept-Encoding", "identity");
        int status = c.getResponseCode();
        if (status == 200) break;
        String location = c.getHeaderField("Location");
        c.disconnect();
        if (!Set.of(301, 302, 303, 307, 308).contains(status) || location == null)
          throw new IOException("模型下载服务暂不可用");
        url = url.resolve(location);
      }
      MessageDigest hash = digest();
      long count = 0;
      try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) {
          if (cancelled.get()) throw new IOException("模型下载已取消");
          if ((count += n) > f.size()) throw new IOException("模型文件大小异常");
          hash.update(buf, 0, n);
          out.write(buf, 0, n);
          if (listener != null) listener.progress(completed + count, total);
        }
      }
      if (cancelled.get() || count != f.size() || !hex(hash.digest()).equals(f.sha256()))
        throw new IOException("模型文件校验失败或下载已取消");
      Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (RuntimeException | IOException e) {
      throw new IOException(cancelled.get() ? "模型下载已取消" : "模型下载或校验失败，请检查网络和存储");
    } finally {
      downloadConnection = null;
      if (c != null) c.disconnect();
      Files.deleteIfExists(part.toPath());
    }
  }

  /** File transcription: SenseVoice if installed; otherwise explicitly enabled gateway Paraformer. */
  public String transcribeWav(File wavFile) throws IOException {
    if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("请在后台识别音频");
    synchronized (modelLock) {
      if (nativeAvailable() && isModelDownloaded()) {
        for (ModelFile f : MODEL) if (!verified(new File(dir, f.name()), f)) throw new IOException("模型校验失败，请重新下载");
        try { return recognizeNative(wavFile); }
        catch (ReflectiveOperationException | LinkageError e) {
          if (!remoteAllowed) throw new IOException("本地模型运行失败，请检查识别组件");
        }
      }
    }
    if (!remoteAllowed || remote == null) throw new IOException("本地识别组件未就绪，可使用系统语音识别或手动启用远程识别");
    return transcribeRemote(wavFile, "audio/wav");
  }

  private static Class<?> sherpa(String name) throws ClassNotFoundException {
    return Class.forName("com.k2fsa.sherpa.onnx." + name);
  }
  private String recognizeNative(File wavFile) throws ReflectiveOperationException, IOException {
    Class<?> configType = sherpa("OfflineRecognizerConfig");
    Object config = configType.getConstructor().newInstance();
    Object model = configType.getMethod("getModelConfig").invoke(config);
    Object sense = model.getClass().getMethod("getSenseVoice").invoke(model);
    sense.getClass().getMethod("setModel", String.class).invoke(sense, new File(dir, "model.int8.onnx").getAbsolutePath());
    sense.getClass().getMethod("setLanguage", String.class).invoke(sense, "auto");
    sense.getClass().getMethod("setUseInverseTextNormalization", boolean.class).invoke(sense, true);
    model.getClass().getMethod("setTokens", String.class).invoke(model, new File(dir, "tokens.txt").getAbsolutePath());
    model.getClass().getMethod("setNumThreads", int.class).invoke(model, Math.min(4, Runtime.getRuntime().availableProcessors()));
    float[] samples = readWav(wavFile);
    Class<?> recognizerType = sherpa("OfflineRecognizer");
    Object recognizer = recognizerType.getConstructor(AssetManager.class, configType).newInstance(null, config);
    try {
      Object stream = recognizerType.getMethod("createStream").invoke(recognizer);
      Class<?> streamType = sherpa("OfflineStream");
      try {
        streamType.getMethod("acceptWaveform", float[].class, int.class).invoke(stream, samples, 16000);
        recognizerType.getMethod("decode", streamType).invoke(recognizer, stream);
        Object result = recognizerType.getMethod("getResult", streamType).invoke(recognizer, stream);
        return (String) result.getClass().getMethod("getText").invoke(result);
      } finally { streamType.getMethod("release").invoke(stream); }
    } finally { recognizerType.getMethod("release").invoke(recognizer); }
  }

  /** Accepts PCM16 mono 16 kHz RIFF, including optional metadata chunks. Bounds memory to 120s. */
  static float[] readWav(File wav) throws IOException {
    try (RandomAccessFile f = new RandomAccessFile(wav, "r")) {
      if (f.readInt() != 0x52494646) throw new IOException("需要 WAV 音频");
      long riffEnd = 8 + Integer.toUnsignedLong(Integer.reverseBytes(f.readInt()));
      if (riffEnd > f.length() || f.readInt() != 0x57415645) throw new IOException("WAV 文件损坏");
      boolean fmt = false;
      long offset = -1, bytes = 0;
      while (f.getFilePointer() + 8 <= riffEnd) {
        int tag = f.readInt();
        long length = Integer.toUnsignedLong(Integer.reverseBytes(f.readInt()));
        long next = f.getFilePointer() + length + (length & 1);
        if (next > riffEnd) throw new IOException("WAV 文件损坏");
        if (tag == 0x666d7420 && length >= 16) {
          int format = Short.toUnsignedInt(Short.reverseBytes(f.readShort()));
          int channels = Short.toUnsignedInt(Short.reverseBytes(f.readShort()));
          int rate = Integer.reverseBytes(f.readInt());
          f.skipBytes(6);
          int bits = Short.toUnsignedInt(Short.reverseBytes(f.readShort()));
          fmt = format == 1 && channels == 1 && rate == 16000 && bits == 16;
        } else if (tag == 0x64617461) { offset = f.getFilePointer(); bytes = length; }
        f.seek(next);
      }
      if (!fmt || offset < 0 || bytes <= 0 || (bytes & 1) != 0 || bytes > 16000L * 2 * 120)
        throw new IOException("请选择 120 秒以内的单声道 16 kHz PCM WAV");
      f.seek(offset);
      float[] samples = new float[(int) (bytes / 2)];
      for (int i = 0; i < samples.length; i++) samples[i] = Short.reverseBytes(f.readShort()) / 32768f;
      return samples;
    }
  }

  /** Explicit cloud action; caller must obtain the user's approval before calling. */
  String transcribeRemote(File wav, String mime) throws IOException {
    if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("请在后台识别音频");
    File payload = null;
    try {
      Remote r = remote.get();
      payload = File.createTempFile("request-asr-", ".json", r.cache());
      JSONObject job = new JSONObject().put("capability", "asr").put("profile", "paraformer");
      MediaPayload.write(payload, MediaProtocol.mediaJob(job, false, null),
          Map.of("audio", new MediaPayload.Slot(wav, mime)));
      JSONObject response = r.api().submitJob(payload, r.api().credential());
      String url = response.getString("statusUrl");
      long deadline = android.os.SystemClock.elapsedRealtime() + 300000;
      while (android.os.SystemClock.elapsedRealtime() < deadline) {
        Thread.sleep(2000);
        JSONObject status = r.api().poll(url, r.api().credential());
        String state = status.getString("status");
        if (state.equals("completed")) return status.getJSONObject("result").getString("text");
        if (MediaProtocol.terminal(state)) throw new IOException("远程语音识别未完成");
      }
      throw new IOException("远程语音识别超时");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("语音识别已取消");
    } catch (Exception e) { throw new IOException("远程语音识别失败，请检查连接和素材"); }
    finally { if (payload != null) payload.delete(); }
  }

  /** System live-microphone path. No cloud recognizer is created and no WAV is misrepresented as live audio. */
  @RequiresPermission(Manifest.permission.RECORD_AUDIO)
  public SpeechRecognizer startSystemRecognition(String language, RecognitionListener listener) {
    if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("请在主线程启动系统语音识别");
    if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
      throw new IllegalStateException("此设备未提供系统离线语音识别");
    SpeechRecognizer recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
    try {
      recognizer.setRecognitionListener(listener);
      Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
          .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
          .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language == null ? "zh-CN" : language)
          .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
          .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
      recognizer.startListening(intent);
      return recognizer; // caller owns stopListening/cancel/destroy on main thread
    } catch (RuntimeException e) { recognizer.destroy(); throw e; }
  }
}
