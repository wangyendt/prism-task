package com.wayne.prismtask;

import java.net.URI;
import java.util.regex.*;

/** Pure input constraints shared by dialogs and JVM tests. */
final class UiRules {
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
  static Trim trim(long duration, long start, long end, boolean studio) {
    if (duration <= 0) throw new IllegalArgumentException("视频时长无效");
    long min = Math.min(duration, 100);
    start = Math.max(0, Math.min(start, duration - min));
    end = Math.max(start + min, Math.min(end, duration));
    if (studio) end = Math.min(end, start + 20000);
    return new Trim(start, end);
  }
}
