package com.wayne.prismtask;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.*;

/** Writes the exact gateway envelope without ever materializing file data as a String. */
public final class MediaPayload {
  public static final long MAX_BODY = 128L * 1024 * 1024;
  public static final long MAX_BINARY = 92L * 1024 * 1024;
  public static final long MAX_VIDEO = 90L * 1024 * 1024;
  private static final Set<String> MIMES = Set.of(
      "image/jpeg", "image/png", "video/mp4", "audio/wav", "audio/flac",
      "audio/mpeg", "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac",
      "audio/ogg", "audio/amr", "audio/webm", "audio/x-wav", "audio/mp3");

  public record Slot(File file, String mime) {}
  private record Entry(File file, long size, String header) {}
  private MediaPayload() {}

  public static void write(File target, JSONObject metadata, Map<String, Slot> files)
      throws IOException, JSONException {
    write(target, metadata, files, MAX_BODY);
  }

  public static void write(File target, JSONObject metadata, Map<String, Slot> files, long maxBody)
      throws IOException, JSONException {
    maxBody = Math.min(MAX_BODY, maxBody);
    if (metadata.has("files") || metadata.has("assets")
        || (metadata.optJSONObject("job") != null && metadata.getJSONObject("job").has("assets")))
      throw new IllegalArgumentException("文件必须通过槽位上传");

    boolean llm = "llm".equals(metadata.optString("kind"));
    if (llm && (!files.isEmpty() || metadata.has("upscale")))
      throw new IOException("语言模型不接受素材槽位");
    JSONObject job = metadata.optJSONObject("job");
    if (job != null && "audio.clone".equals(job.optString("task"))) {
      if (!"studio".equals(metadata.optString("kind"))) throw new IOException("参考音色需要高级视频工坊凭证");
      MediaProtocol.studioJob(job);
      Slot audio = files.get("audio");
      if (files.size() != 1 || audio == null || !VoiceLibrary.isAudioMime(audio.mime()))
        throw new IOException("请选择参考音频");
    }
    String json = metadata.toString();
    String prefix = llm ? json
        : json.substring(0, json.length() - 1) + (metadata.length() == 0 ? "" : ",") + "\"files\":{";
    long total = prefix.getBytes(StandardCharsets.UTF_8).length + (llm ? 0 : 2);
    List<Entry> entries = new ArrayList<>();
    long binary = 0;
    // Validate the complete encoded size before writing a potentially large temporary payload.
    for (Map.Entry<String, Slot> item : files.entrySet()) {
      Slot slot = item.getValue();
      if (!item.getKey().matches("[A-Za-z0-9_]{1,64}") || slot == null || slot.file() == null
          || slot.mime() == null || !MIMES.contains(slot.mime()) || !slot.file().isFile())
        throw new IOException("素材槽位无效");
      long size = slot.file().length();
      long limit = slot.mime().startsWith("image/") ? Api.MAX_IMAGE :
          slot.mime().startsWith("video/") ? MAX_VIDEO : 48L * 1024 * 1024;
      if (size <= 0 || size > limit) throw new IOException("上传素材超过大小限制");
      binary += size;
      if (binary > MAX_BINARY) throw new IOException("素材合计过大，请缩短视频或减少图片");
      String header = (entries.isEmpty() ? "" : ",") + JSONObject.quote(item.getKey())
          + ":{\"mime\":" + JSONObject.quote(slot.mime()) + ",\"data\":\"";
      total += header.getBytes(StandardCharsets.UTF_8).length + 2 + 4 * ((size + 2) / 3);
      if (total > maxBody) throw new IOException("上传素材超过大小限制");
      entries.add(new Entry(slot.file(), size, header));
    }
    if (total > maxBody) throw new IOException("上传内容过大");

    File part = File.createTempFile("media-payload-", ".part", target.getAbsoluteFile().getParentFile());
    try {
      try (OutputStream out = new BufferedOutputStream(new FileOutputStream(part))) {
        utf8(out, prefix);
        for (Entry entry : entries) {
          utf8(out, entry.header());
          encode(out, entry);
          utf8(out, "\"}");
        }
        if (!llm) utf8(out, "}}");
      }
      if (part.length() != total) throw new IOException("上传内容大小异常");
      Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(part.toPath());
    }
  }

  private static void encode(OutputStream out, Entry entry) throws IOException {
    OutputStream nonClosing = new FilterOutputStream(out) {
      @Override public void write(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
      }
      @Override public void close() throws IOException { flush(); }
    };
    try (InputStream in = new FileInputStream(entry.file());
         OutputStream encoder = Base64.getEncoder().wrap(nonClosing)) {
      long read = 0;
      byte[] buffer = new byte[32 * 1024];
      int n;
      while ((n = in.read(buffer)) != -1) {
        if ((read += n) > entry.size()) throw new IOException("素材在上传准备时发生变化");
        encoder.write(buffer, 0, n);
      }
      if (read != entry.size()) throw new IOException("素材在上传准备时发生变化");
    }
  }

  private static void utf8(OutputStream out, String s) throws IOException {
    out.write(s.getBytes(StandardCharsets.UTF_8));
  }
}
