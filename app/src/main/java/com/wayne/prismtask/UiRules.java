package com.wayne.prismtask;

import java.net.URI;
import java.util.regex.*;

/** Pure input constraints shared by dialogs and JVM tests. */
final class UiRules {
  static int statusColor(String status) {
    return switch (status) {
      case "submitting" -> 0xff64d8e8;
      case "uploading" -> 0xff38bdf8;
      case "downloading" -> 0xff34d399;
      case "queued" -> 0xfff2c97d;
      case "running" -> 0xff5ec8f2;
      case "upscaling" -> 0xffa8b4ff;
      case "completed" -> 0xff5ce0b8;
      case "failed" -> 0xfff28b82;
      case "cancelled" -> 0xff7e95a3;
      case "needs_input" -> 0xfff2b872;
      default -> 0xff7e95a3;
    };
  }

  static double statusProgress(String status, long elapsedMs) {
    return statusProgress(status, elapsedMs, 0, 0);
  }

  static boolean isTransfer(String status) {
    return "uploading".equals(status) || "downloading".equals(status);
  }

  static double statusProgress(String status, long elapsedMs, long done, long total) {
    if (isTransfer(status)) return total > 0 ? Math.max(0, Math.min(100, done * 100.0 / total)) : 0;
    double seconds = Math.max(0, elapsedMs) / 1000.0;
    return switch (status) {
      case "submitting" -> 12;
      case "queued" -> 22;
      case "running" -> 30 + 54 * (1 - Math.exp(-seconds / 90));
      case "upscaling" -> 86 + 10 * (1 - Math.exp(-seconds / 45));
      case "completed", "failed", "cancelled" -> 100;
      case "needs_input" -> 70;
      default -> 0;
    };
  }

  static String transferText(String status, long done, long total) {
    String label = "uploading".equals(status) ? "上传中" : "下载作品";
    if (total <= 0) return String.format(java.util.Locale.ROOT, "%s · %.1f MiB · 等待总大小", label, done / 1048576.0);
    return String.format(java.util.Locale.ROOT, "%s · %.1f / %.1f MiB · %d%%", label,
        done / 1048576.0, total / 1048576.0, Math.round(statusProgress(status, 0, done, total)));
  }

  static boolean isInsideRect(float x, float y, float left, float top, float right, float bottom) {
    return x >= left && x <= right && y >= top && y <= bottom;
  }

  static boolean isBackdropTap(float downX, float downY, float upX, float upY,
      float left, float top, float right, float bottom, float touchSlop) {
    return !isInsideRect(downX, downY, left, top, right, bottom)
        && !isInsideRect(upX, upY, left, top, right, bottom)
        && Math.hypot(upX - downX, upY - downY) <= touchSlop;
  }

  private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"，。！？]+", Pattern.CASE_INSENSITIVE);
  static boolean hasDouyinUrl(String text) {
    if (text == null) return false;
    Matcher m = URL.matcher(text);
    while (m.find()) try {
      String host = URI.create(m.group()).getHost();
      if (host != null && (host.equalsIgnoreCase("douyin.com") ||
          host.toLowerCase(java.util.Locale.ROOT).endsWith(".douyin.com"))) return true;
    } catch (IllegalArgumentException ignored) {}
    return false;
  }
  record Trim(long start, long end) {}
  static Trim trim(long duration, long start, long end, long maxDuration) {
    if (duration <= 0) throw new IllegalArgumentException("视频时长无效");
    long min = Math.min(duration, 100);
    start = Math.max(0, Math.min(start, duration - min));
    end = Math.max(start + min, Math.min(end, duration));
    end = start + Math.min(end - start, maxDuration);
    return new Trim(start, end);
  }
}
