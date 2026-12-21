package com.wayne.prismtask;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.*;

/** App-private reusable reference audio; independent of job history. */
public final class VoiceLibrary {
  public record Voice(String id, String name, String transcript, String mime, String filename, long size, long created) {}
  public static final long MAX_AUDIO = 48L * 1024 * 1024;
  private static final Map<String,String> EXT = Map.ofEntries(
      Map.entry("audio/wav", ".wav"), Map.entry("audio/x-wav", ".wav"),
      Map.entry("audio/mpeg", ".mp3"), Map.entry("audio/mp3", ".mp3"),
      Map.entry("audio/flac", ".flac"), Map.entry("audio/mp4", ".m4a"),
      Map.entry("audio/m4a", ".m4a"), Map.entry("audio/x-m4a", ".m4a"),
      Map.entry("audio/aac", ".aac"), Map.entry("audio/ogg", ".ogg"),
      Map.entry("audio/amr", ".amr"), Map.entry("audio/webm", ".webm"));
  private final File index, directory;
  private final List<Voice> entries = new ArrayList<>();

  public VoiceLibrary(File base) throws IOException, JSONException {
    index = new File(base, "voices.json");
    directory = new File(base, "voices");
    Files.createDirectories(directory.toPath());
    if (index.isFile()) {
      JSONArray list = new JSONArray(new String(Files.readAllBytes(index.toPath()), StandardCharsets.UTF_8));
      for (int i=0;i<list.length();i++) {
        JSONObject v = list.getJSONObject(i);
        Voice voice = new Voice(v.getString("id"), v.getString("name"), v.getString("transcript"),
            v.getString("mime"), v.getString("filename"), v.getLong("size"), v.getLong("created"));
        audio(voice);
        if (!isAudioMime(voice.mime())) throw new IOException("音频格式无效");
        entries.add(voice);
      }
    } else commit(List.of());
  }
  public static boolean isAudioMime(String mime) { return mime != null && EXT.containsKey(mime); }
  public static String defaultName(String filename) {
    if (filename == null) return "新音色";
    String name = filename.replaceFirst("\\.[^.]+$", "").trim();
    return name.isEmpty() ? "新音色" : name;
  }
  public synchronized List<Voice> list() { return List.copyOf(entries); }
  public File audio(Voice voice) {
    if (!voice.filename().matches("[A-Za-z0-9_-]+\\.[a-z0-9]+")) throw new IllegalArgumentException("文件名无效");
    File file = new File(directory, voice.filename());
    if (Files.isSymbolicLink(file.toPath())) throw new IllegalArgumentException("文件名无效");
    return file;
  }
  private Voice find(String id) {
    for (Voice v : entries) if (v.id().equals(id)) return v;
    throw new IllegalArgumentException("音色不存在");
  }
  private static String name(String name) {
    if (name == null || name.isBlank()) throw new IllegalArgumentException("请输入音色名称");
    return name.trim();
  }
  private static String transcript(String text) {
    if (text == null) return "";
    if (text.length() > 1000) throw new IllegalArgumentException("参考音频原文最多 1000 字");
    return text;
  }
  public synchronized Voice add(String name, String transcript, String mime, File source) throws IOException, JSONException {
    return change(null, name, transcript, mime, source);
  }
  public synchronized Voice edit(String id, String name, String transcript) throws IOException, JSONException {
    return change(find(id), name, transcript, null, null);
  }
  public synchronized Voice replace(String id, String name, String transcript, String mime, File source) throws IOException, JSONException {
    return change(find(id), name, transcript, mime, source);
  }
  private Voice change(Voice old, String name, String text, String mime, File source) throws IOException, JSONException {
    name = name(name); text = transcript(text);
    String id = old == null ? UUID.randomUUID().toString() : old.id();
    File copy = null;
    if (source != null) {
      if (!isAudioMime(mime) || !source.isFile()) throw new IOException("请选择参考音频");
      copy = new File(directory, id + "-" + UUID.randomUUID() + EXT.get(mime));
      try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(copy)) {
        if (MediaApi.copyBounded(in, out, MAX_AUDIO) == 0) throw new IOException("音频为空");
      } catch (IOException e) { copy.delete(); throw e; }
    } else if (old == null) throw new IOException("请选择参考音频");
    Voice v = new Voice(id, name, text, copy == null ? old.mime() : mime,
        copy == null ? old.filename() : copy.getName(), copy == null ? old.size() : copy.length(),
        old == null ? System.currentTimeMillis() : old.created());
    List<Voice> next = new ArrayList<>(entries);
    if (old == null) next.add(v); else next.set(next.indexOf(old), v);
    try { commit(next); } catch (IOException | JSONException e) { if (copy != null) copy.delete(); throw e; }
    if (old != null && copy != null) audio(old).delete();
    return v;
  }
  public synchronized void delete(String id) throws IOException, JSONException {
    Voice voice = find(id);
    List<Voice> next = new ArrayList<>(entries); next.remove(voice);
    commit(next);
    audio(voice).delete();
  }
  private void commit(List<Voice> next) throws IOException, JSONException {
    JSONArray list = new JSONArray();
    for (Voice v : next) list.put(new JSONObject().put("id",v.id()).put("name",v.name())
      .put("transcript",v.transcript()).put("mime",v.mime()).put("filename",v.filename())
      .put("size",v.size()).put("created",v.created()));
    File part = File.createTempFile("voices-", ".tmp", index.getAbsoluteFile().getParentFile());
    try {
      try (FileOutputStream out = new FileOutputStream(part)) {
        out.write(list.toString().getBytes(StandardCharsets.UTF_8)); out.getFD().sync();
      }
      Files.move(part.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally { Files.deleteIfExists(part.toPath()); }
    entries.clear(); entries.addAll(next);
  }
}
