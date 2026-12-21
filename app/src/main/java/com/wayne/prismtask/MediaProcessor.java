package com.wayne.prismtask;

import android.content.Context;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Effect;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.FrameDropEffect;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Blocking media helpers; call from a worker. Output is published only after validation. */
@OptIn(markerClass = UnstableApi.class)
public final class MediaProcessor {
  public static final int MEDIA_PIXELS = 3_000_000, STUDIO_PIXELS = 8_000_000, MEDIA_EDGE = 3072;
  public record VideoMeta(int width, int height, long durationMs, int rotation, int estimatedFrames, long sizeBytes) {}
  private MediaProcessor() {}

  public static File prepareImageForMedia(Context context, File src, int maxPixels, int maxEdge, File dst)
      throws IOException {
    if (maxPixels < 1 || maxPixels > STUDIO_PIXELS || maxEdge < 1 || maxEdge > 8192)
      throw new IllegalArgumentException("图片尺寸限制无效");
    Bitmap bitmap = ImageDecoder.decode(src, Math.min(maxEdge, 4096));
    if (bitmap == null) throw new IOException("图片无法解码");
    File part = null;
    try {
      double scale = Math.min(1, Math.min(maxEdge / (double) Math.max(bitmap.getWidth(), bitmap.getHeight()),
          Math.sqrt(maxPixels / ((double) bitmap.getWidth() * bitmap.getHeight()))));
      if (scale < 1) {
        Bitmap smaller = Bitmap.createScaledBitmap(bitmap, Math.max(1, (int) (bitmap.getWidth() * scale)),
            Math.max(1, (int) (bitmap.getHeight() * scale)), true);
        if (smaller != bitmap) { bitmap.recycle(); bitmap = smaller; }
      }
      boolean png = dst.getName().toLowerCase(Locale.ROOT).endsWith(".png");
      part = part(dst);
      for (int quality : new int[]{94, 82, 65, 50}) {
        try (OutputStream out = new FileOutputStream(part)) {
          if (!bitmap.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, quality, out))
            throw new IOException("图片编码失败");
        }
        if (part.length() > 0 && part.length() <= Api.MAX_IMAGE) {
          publish(part, dst);
          return dst;
        }
        if (png) {
          Bitmap smaller = Bitmap.createScaledBitmap(bitmap, Math.max(1, bitmap.getWidth() * 3 / 4),
              Math.max(1, bitmap.getHeight() * 3 / 4), true);
          if (smaller != bitmap) { bitmap.recycle(); bitmap = smaller; }
        }
      }
      throw new IOException("图片编码后超过大小限制");
    } finally {
      bitmap.recycle();
      if (part != null) part.delete();
    }
  }

  public static VideoMeta probeVideo(Context context, File video) throws IOException {
    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
    try {
      retriever.setDataSource(video.getAbsolutePath());
      int w = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
      int h = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
      long duration = Long.parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
      String rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
      int turn = rotation == null ? 0 : Integer.parseInt(rotation);
      int frames = 0;
      if (Build.VERSION.SDK_INT >= 28) {
        String count = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
        if (count != null) frames = Integer.parseInt(count);
      }
      if (frames <= 0) {
        String fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE);
        frames = (int) Math.ceil(duration * (fps == null ? 30 : Double.parseDouble(fps)) / 1000);
      }
      if (w <= 0 || h <= 0 || duration <= 0 || frames <= 0) throw new IOException("视频尺寸或时长无效");
      return new VideoMeta(w, h, duration, turn, frames, video.length());
    } catch (RuntimeException e) { throw new IOException("视频无法解析"); }
    finally { retriever.release(); }
  }

  public static Bitmap videoThumbnail(File video, int maxSide) throws IOException {
    if (maxSide < 1 || maxSide > 2048) throw new IllegalArgumentException();
    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
    try {
      retriever.setDataSource(video.getAbsolutePath());
      Bitmap bitmap;
      if (Build.VERSION.SDK_INT >= 27) {
        int w = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
        int h = Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        String turn = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
        if ("90".equals(turn) || "270".equals(turn)) { int t = w; w = h; h = t; }
        double ratio = Math.min(1, maxSide / (double) Math.max(w, h));
        bitmap = retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            Math.max(1, (int) (w * ratio)), Math.max(1, (int) (h * ratio)));
      } else {
        bitmap = retriever.getFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
      }
      if (bitmap == null) throw new IOException("无法读取视频缩略图");
      double ratio = Math.min(1, maxSide / (double) Math.max(bitmap.getWidth(), bitmap.getHeight()));
      if (ratio == 1) return bitmap;
      Bitmap scaled = Bitmap.createScaledBitmap(bitmap, Math.max(1, (int) (bitmap.getWidth() * ratio)),
          Math.max(1, (int) (bitmap.getHeight() * ratio)), true);
      if (scaled != bitmap) bitmap.recycle();
      return scaled;
    } catch (RuntimeException e) { throw new IOException("无法读取视频缩略图"); }
    finally { retriever.release(); }
  }

  public static File copyUriBounded(Context context, Uri uri, File dst, long maxBytes) throws IOException {
    File part = part(dst);
    try {
      try (InputStream in = context.getContentResolver().openInputStream(uri);
           OutputStream out = new FileOutputStream(part)) {
        if (in == null || MediaApi.copyBounded(in, out, maxBytes) == 0) throw new IOException("素材为空");
      }
      publish(part, dst);
      return dst;
    } finally { part.delete(); }
  }

  public static String normalizeMime(String mime, String name) {
    String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT).split(";", 2)[0].trim();
    m = switch (m) {
      case "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "audio/wav";
      case "audio/mp3", "audio/x-mp3" -> "audio/mpeg";
      case "audio/x-flac" -> "audio/flac";
      case "audio/x-m4a", "audio/m4a" -> "audio/mp4";
      case "audio/x-aac" -> "audio/aac";
      case "audio/x-amr" -> "audio/amr";
      case "image/jpg" -> "image/jpeg";
      case "video/x-m4v" -> "video/mp4";
      default -> m;
    };
    if (m.matches("(audio|image|video)/[a-z0-9.+-]+")) return m;
    String ext = name == null ? "" : name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    return switch (ext) {
      case "wav" -> "audio/wav"; case "mp3" -> "audio/mpeg"; case "flac" -> "audio/flac";
      case "m4a" -> "audio/mp4"; case "aac" -> "audio/aac"; case "ogg", "opus" -> "audio/ogg";
      case "amr" -> "audio/amr"; case "webm" -> "video/webm";
      case "jpg", "jpeg" -> "image/jpeg"; case "png" -> "image/png"; case "webp" -> "image/webp";
      case "gif" -> "image/gif"; case "heic", "heif" -> "image/heif";
      case "mp4", "m4v" -> "video/mp4"; case "mov" -> "video/quicktime"; case "3gp" -> "video/3gpp";
      default -> "application/octet-stream";
    };
  }

  public static File prepareVideo(Context context, Uri src, long startMs, long endMs,
      int maxPixels, int maxFrames, long maxBytes, File dst) throws IOException {
    File input = File.createTempFile("video-input-", ".tmp", context.getCacheDir());
    try {
      // Source may be significantly larger than the compressed gateway output.
      copyUriBounded(context, src, input, 1024L * 1024 * 1024);
      return prepareVideo(context, input, startMs, endMs, maxPixels, maxFrames, maxBytes, dst);
    } finally { input.delete(); }
  }

  public static File prepareVideo(Context context, File src, long startMs, long endMs,
      int maxPixels, int maxFrames, long maxBytes, File dst) throws IOException {
    if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("请在后台处理视频");
    if (maxPixels < 256 || maxFrames < 1 || maxBytes < 1024) throw new IllegalArgumentException("视频限制无效");
    VideoMeta meta = probeVideo(context, src);
    long end = endMs <= 0 ? meta.durationMs() : Math.min(meta.durationMs(), endMs);
    if (startMs < 0 || end <= startMs) throw new IllegalArgumentException("视频截取区间无效");
    File temp = part(dst);
    try {
      if ((long) meta.width() * meta.height() <= maxPixels && Math.max(meta.width(), meta.height()) <= 2048
          && remux(src, startMs, end, meta.durationMs(), meta.rotation(), maxFrames, maxBytes, temp)
          && fits(context, temp, maxPixels, maxFrames, maxBytes)) {
        publish(temp, dst);
        return dst;
      }
      long duration = end - startMs;
      int width = meta.width(), height = meta.height();
      if (meta.rotation() == 90 || meta.rotation() == 270) { int t = width; width = height; height = t; }
      double scale = Math.min(Math.min(1, 2048d / Math.max(width,height)), Math.sqrt(maxPixels / ((double) width * height)));
      int w = Math.max(2, (int) (width * scale) / 2 * 2);
      int h = Math.max(2, (int) (height * scale) / 2 * 2);
      if ((long) w * h > maxPixels) throw new IOException("视频尺寸限制过小");
      float frameRate = Math.min(30f, (float) (Math.max(1, maxFrames - 1) * 1000d / duration));
      int bitrate = (int) Math.min(12_000_000, Math.max(32_000, maxBytes * 8d * 1000 / duration * .78 - 128_000));
      IOException lastError = null;
      for (int attempt = 0; attempt < 3; attempt++) {
        Files.deleteIfExists(temp.toPath());
        try {
          transcode(context, src, startMs, end, w, h, frameRate, bitrate, temp);
          if (fits(context, temp, maxPixels, maxFrames, maxBytes)) {
            publish(temp, dst);
            return dst;
          }
        } catch (IOException e) {
          if (Thread.currentThread().isInterrupted()) throw e;
          lastError = e;
        }
        frameRate *= .7f;
        bitrate = Math.max(16000, bitrate / 2);
        w = Math.max(2, w * 3 / 8 * 2);
        h = Math.max(2, h * 3 / 8 * 2);
      }
      if (lastError != null && !temp.isFile()) throw lastError;
      throw new IOException("压缩后仍超过视频限制，请缩短片段");
    } finally { temp.delete(); }
  }

  private static boolean fits(Context context, File file, int pixels, int frames, long bytes) throws IOException {
    if (!file.isFile() || file.length() == 0 || file.length() > bytes) return false;
    VideoMeta m = probeVideo(context, file);
    if ((long) m.width() * m.height() > pixels || Math.max(m.width(),m.height()) > 2048) return false;
    MediaExtractor ex = new MediaExtractor();
    try {
      ex.setDataSource(file.getAbsolutePath());
      for (int i = 0; i < ex.getTrackCount(); i++) {
        if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) {
          ex.selectTrack(i);
          int n = 0;
          while (ex.getSampleTime() >= 0) {
            if (++n > frames) return false;
            if (!ex.advance()) break;
          }
          return n > 0;
        }
      }
      return false;
    } finally { ex.release(); }
  }

  /** Only sync-aligned trim is lossless. Non-sync cuts go through the codec path. */
  private static boolean remux(File src, long start, long end, long duration, int rotation,
      int maxFrames, long maxBytes, File out) {
    MediaExtractor ex = new MediaExtractor();
    MediaMuxer mux = null;
    boolean started = false;
    try {
      ex.setDataSource(src.getAbsolutePath());
      int video = -1, audio = -1;
      for (int i = 0; i < ex.getTrackCount(); i++) {
        String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
        if (mime.startsWith("video/") && video < 0) {
          if (!Set.of("video/avc", "video/hevc").contains(mime)) return false;
          video = i;
        } else if (mime.startsWith("audio/") && audio < 0) {
          if (!"audio/mp4a-latm".equals(mime)) return false;
          audio = i;
        }
      }
      if (video < 0) return false;
      ex.selectTrack(video);
      // Cutting at an arbitrary presentation timestamp can discard reference frames needed
      // by B-frames. Require an end sync boundary (or the complete tail).
      if (end < duration) {
        ex.seekTo(end * 1000, MediaExtractor.SEEK_TO_NEXT_SYNC);
        if (ex.getSampleTime() != end * 1000) return false;
      }
      ex.seekTo(start * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
      long origin = ex.getSampleTime();
      if (origin < 0 || (start > 0 && origin != start * 1000)) return false;
      if (audio >= 0) ex.selectTrack(audio);
      ex.seekTo(origin, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
      mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
      mux.setOrientationHint(rotation);
      int v = mux.addTrack(ex.getTrackFormat(video)), a = audio < 0 ? -1 : mux.addTrack(ex.getTrackFormat(audio));
      mux.start(); started = true;
      ByteBuffer buffer = ByteBuffer.allocateDirect(16 * 1024 * 1024);
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      int frames = 0;
      long bytes = 0;
      while (ex.getSampleTime() >= 0) {
        long time = ex.getSampleTime();
        int track = ex.getSampleTrackIndex();
        if (time >= origin && (end == duration || time < end * 1000)) {
          if (track == video && ++frames > maxFrames) return false;
          buffer.clear();
          if (Build.VERSION.SDK_INT >= 28 && ex.getSampleSize() > buffer.capacity()) return false;
          int n = ex.readSampleData(buffer, 0);
          if (n < 0 || n > buffer.capacity() || (bytes += n) > maxBytes) return false;
          if ((ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) return false;
          info.set(0, n, time - origin, (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
              ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
          mux.writeSampleData(track == video ? v : a, buffer, info);
        }
        if (!ex.advance()) break;
      }
      mux.stop(); started = false;
      return frames > 0;
    } catch (IOException | RuntimeException e) { return false; }
    finally {
      ex.release();
      if (mux != null) {
        if (started) try { mux.stop(); } catch (RuntimeException ignored) {}
        try { mux.release(); } catch (RuntimeException ignored) {}
      }
    }
  }

  /** Media3 uses platform MediaCodec decode/encode, GL scaling and AAC audio encoding. */
  private static void transcode(Context context, File src, long start, long end, int w, int h,
      float fps, int bitrate, File out) throws IOException {
    HandlerThread thread = new HandlerThread("prism-transcode");
    thread.start();
    Handler handler = new Handler(thread.getLooper());
    CountDownLatch done = new CountDownLatch(1);
    java.util.concurrent.atomic.AtomicReference<Transformer> transformer = new java.util.concurrent.atomic.AtomicReference<>();
    java.util.concurrent.atomic.AtomicBoolean succeeded = new java.util.concurrent.atomic.AtomicBoolean();
    handler.post(() -> {
      try {
        List<Effect> effects = List.of(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT),
            FrameDropEffect.createDefaultFrameDropEffect(fps));
        MediaItem item = new MediaItem.Builder().setUri(Uri.fromFile(src))
            .setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder().setStartPositionMs(start)
                .setEndPositionMs(end).build()).build();
        EditedMediaItem edited = new EditedMediaItem.Builder(item).setEffects(new Effects(List.of(), effects)).build();
        Transformer t = new Transformer.Builder(context.getApplicationContext())
            .setVideoMimeType(MimeTypes.VIDEO_H264).setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(new DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder().setBitrate(bitrate).build()).build())
            .addListener(new Transformer.Listener() {
              @Override public void onCompleted(Composition composition, ExportResult result) {
                succeeded.set(true); done.countDown();
              }
              @Override public void onError(Composition composition, ExportResult result, ExportException error) {
                done.countDown();
              }
            }).build();
        transformer.set(t);
        t.start(edited, out.getAbsolutePath());
      } catch (RuntimeException e) { done.countDown(); }
    });
    try {
      if (!done.await(10, TimeUnit.MINUTES)) throw new IOException("视频压缩超时");
      if (!succeeded.get()) throw new IOException("设备无法编码此视频，请尝试缩短或转换格式");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("视频处理已取消");
    } finally {
      handler.post(() -> {
        Transformer t = transformer.get();
        if (t != null && !succeeded.get()) t.cancel();
        thread.quitSafely();
      });
      try { thread.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
  }

  private static File part(File dst) throws IOException {
    return File.createTempFile("prepare-", ".part", dst.getAbsoluteFile().getParentFile());
  }
  private static void publish(File part, File dst) throws IOException {
    Files.move(part.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }
}
