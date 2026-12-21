package com.wayne.prismtask;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.*;
import androidx.annotation.RequiresPermission;
import java.io.*;
import java.nio.*;
import java.util.UUID;

/** One recording at a time; callbacks run on the recording worker, not the UI thread. */
public final class AudioRecorder {
  public static final int SAMPLE_RATE = 16000, MAX_SECONDS = 120;
  public interface Listener {
    void progress(double elapsedSeconds, int amplitude);
    default void finished(File wav, String error) {}
  }
  private final Context context;
  private volatile boolean stopping, cancelled;
  private Thread worker;
  private volatile File output;

  public AudioRecorder(Context context) { this.context = context.getApplicationContext(); }

  @RequiresPermission(Manifest.permission.RECORD_AUDIO)
  public synchronized File start(Listener listener) throws IOException {
    if (worker != null) throw new IllegalStateException("录音正在进行");
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
      throw new IOException("请先授予录音权限");
    int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    if (min <= 0) throw new IOException("设备不支持录音格式");
    File dir = new File(context.getCacheDir(), "recordings");
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建录音文件");
    File wav = new File(dir, UUID.randomUUID() + ".wav");
    AudioRecord audio = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, 6400));
    try {
      if (audio.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("录音设备不可用");
      audio.startRecording();
      if (audio.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("无法开始录音");
    } catch (RuntimeException | IOException e) {
      audio.release();
      throw new IOException("无法开始录音");
    }
    stopping = cancelled = false;
    output = wav;
    worker = new Thread(() -> capture(audio, wav, listener), "prism-audio");
    worker.start();
    return wav;
  }

  private void capture(AudioRecord audio, File wav, Listener listener) {
    String error = null;
    int samples = 0;
    try (RandomAccessFile file = new RandomAccessFile(wav, "rw")) {
      file.write(header(0));
      short[] pcm = new short[1600];
      ByteBuffer bytes = ByteBuffer.allocate(pcm.length * 2).order(ByteOrder.LITTLE_ENDIAN);
      long deadline = android.os.SystemClock.elapsedRealtime() + MAX_SECONDS * 1000L;
      while (!stopping && samples < SAMPLE_RATE * MAX_SECONDS
          && android.os.SystemClock.elapsedRealtime() < deadline) {
        int n = audio.read(pcm, 0, Math.min(pcm.length, SAMPLE_RATE * MAX_SECONDS - samples));
        if (n < 0) { if (stopping) break; throw new IOException(); }
        if (n == 0) continue;
        int peak = 0;
        bytes.clear();
        for (int i = 0; i < n; i++) {
          bytes.putShort(pcm[i]);
          peak = Math.max(peak, Math.abs((int) pcm[i]));
        }
        file.write(bytes.array(), 0, n * 2);
        samples += n;
        if (listener != null) listener.progress(samples / (double) SAMPLE_RATE, peak);
      }
      file.seek(0);
      file.write(header(samples * 2));
      if (samples == 0 && !cancelled) throw new IOException();
    } catch (Exception e) { error = "录音失败，请检查权限和存储空间"; }
    boolean discard;
    synchronized (this) {
      try { audio.stop(); } catch (RuntimeException ignored) {}
      audio.release();
      discard = cancelled || error != null;
      if (discard) { wav.delete(); output = null; }
      worker = null;
    }
    if (listener != null) listener.finished(discard ? null : wav, error);
  }

  private static byte[] header(int bytes) {
    ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
    h.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66)
        .putInt(16).putShort((short) 1).putShort((short) 1).putInt(SAMPLE_RATE)
        .putInt(SAMPLE_RATE * 2).putShort((short) 2).putShort((short) 16)
        .putInt(0x61746164).putInt(bytes);
    return h.array();
  }
  /** Stop/cancel signals are nonblocking; use finished() for the finalized WAV. */
  public synchronized void stop() { stopping = true; }
  public synchronized void cancel() { if (worker != null) { cancelled = true; stopping = true; } }
  public synchronized boolean isRecording() { return worker != null; }
  public File output() { return output; }
}
