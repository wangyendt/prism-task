package com.wayne.prismtask;

import java.net.URI;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.*;
import org.json.JSONArray;
import org.json.JSONObject;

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
    return statusProgress(status, elapsedMs, done, total, null);
  }

  private static double realProgress(JSONObject progress) {
    double percent = MediaProtocol.progressNumber(progress, "percent");
    if (Double.isFinite(percent) && percent <= 100) return Math.max(0, Math.min(100, percent));
    double current = MediaProtocol.progressNumber(progress, "current"), total = MediaProtocol.progressNumber(progress, "total");
    if (Double.isFinite(current) && Double.isFinite(total) && total > 0) return Math.min(100, current / total * 100);
    return Double.NaN;
  }

  static double statusProgress(String status, long elapsedMs, long done, long total, JSONObject progress) {
    if (isTransfer(status)) return total > 0 ? Math.max(0, Math.min(100, done * 100.0 / total)) : 0;
    double real = realProgress(progress);
    if (!Protocol.terminal(status) && Double.isFinite(real)) return real;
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

  private static String metric(double value) {
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
  }

  private static String seconds(double value) {
    // Round the actual double, matching JavaScript's toFixed(1).
    return new BigDecimal(value).setScale(1, RoundingMode.HALF_UP).toPlainString() + "s";
  }

  static String progressDetail(JSONObject progress) {
    if (progress == null) return "";
    double position = MediaProtocol.progressNumber(progress, "queuePosition");
    String phase = progress.optString("phase", "");
    if (Double.isFinite(position) && position > 0 && (phase.isEmpty() || phase.equals("queued") || phase.equals("queue")))
      return "排队中 · 第 " + metric(position) + " 位";
    List<String> parts = new ArrayList<>();
    if (progress.opt("label") instanceof String label && !label.isBlank()) parts.add(label.trim());
    double done = MediaProtocol.progressNumber(progress, "secondsDone"), duration = MediaProtocol.progressNumber(progress, "secondsTotal");
    boolean hasSeconds = Double.isFinite(done) && Double.isFinite(duration) && duration > 0;
    if (hasSeconds) parts.add(seconds(done) + " / " + seconds(duration));
    double current = MediaProtocol.progressNumber(progress, "current"), total = MediaProtocol.progressNumber(progress, "total");
    String unit = progress.optString("unit", "");
    if (Double.isFinite(current) && Double.isFinite(total) && total > 0) {
      String suffix = switch (unit) {
        case "frames" -> " 帧";
        case "images" -> " 张";
        case "items" -> " 项";
        case "chunks", "segments" -> " 段";
        case "shots" -> " 镜";
        case "steps" -> " 步";
        default -> "";
      };
      String count = metric(current) + " / " + metric(total) + suffix;
      if (hasSeconds && unit.equals("frames")) parts.set(parts.size()-1, parts.get(parts.size()-1) + "（" + count + "）");
      else parts.add(count);
    }
    double step = MediaProtocol.progressNumber(progress, "step"), steps = MediaProtocol.progressNumber(progress, "steps");
    if (!unit.equals("steps") && Double.isFinite(step) && Double.isFinite(steps) && steps > 0)
      parts.add("步数 " + metric(step) + "/" + metric(steps));
    double percent = realProgress(progress);
    if (Double.isFinite(percent)) parts.add(Math.round(percent) + "%");
    JSONArray gpus = progress.optJSONArray("gpus");
    if (gpus != null && gpus.length() > 1) parts.add("并行 " + gpus.length() + " 卡");
    return String.join(" · ", parts).replace("） · ", "）· ");
  }

  /** Non-transfer job metadata, using total job time even with live backend metrics. */
  static String jobProgressText(String status, String label, String stage, long created, long finished,
      long now, JSONObject progress) {
    boolean live = !Protocol.terminal(status);
    String detail = live ? progressDetail(progress) : "";
    String text = detail.isEmpty() ? label + (stage.isBlank() || label.equals(stage) ? "" : " · " + stage) : detail;
    long end = live ? now : finished;
    if (created <= 0 || end <= 0) return text;
    long seconds = Math.max(0, end - created) / 1000;
    String duration = seconds < 60 ? seconds + " 秒" : seconds / 60 + " 分 " + seconds % 60 + " 秒";
    return text + (live ? " · 已用时 " : " · 用时 ") + duration;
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
