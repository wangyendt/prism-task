package com.wayne.prismtask;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.*;

/** App-private IP groups, including empty groups, with atomic metadata commits. */
public final class CharacterLibrary {
  public record Character(String id, String group, String name, String prompt,
      String imageName, String sourceEngine, long createdAt) {}
  private final File index, images;
  private final List<Character> entries = new ArrayList<>();
  private final Set<String> groups = new LinkedHashSet<>();

  public CharacterLibrary(File base) throws IOException, JSONException {
    index = new File(base, "characters.json");
    images = new File(base, "characters");
    Files.createDirectories(images.toPath());
    if (index.isFile()) {
      JSONObject data = new JSONObject(new String(Files.readAllBytes(index.toPath()), StandardCharsets.UTF_8));
      JSONArray g = data.getJSONArray("groups"), c = data.getJSONArray("characters");
      for (int i = 0; i < g.length(); i++) groups.add(g.getString(i));
      for (int i = 0; i < c.length(); i++) {
        JSONObject v = c.getJSONObject(i);
        String image = v.getString("imageName");
        if (!image.matches("[A-Za-z0-9_-]+\\.[a-z0-9]+")) throw new IOException("Invalid image name");
        Character item = new Character(v.getString("id"), v.getString("group"),
            v.getString("name"), v.optString("prompt"), image, v.optString("sourceEngine", "codex"),
            v.getLong("createdAt"));
        entries.add(item);
        groups.add(item.group());
      }
    }
  }

  public synchronized List<String> listGroups() { return List.copyOf(groups); }
  public synchronized List<Character> list() { return List.copyOf(entries); }
  public synchronized List<Character> list(String group) {
    List<Character> result = new ArrayList<>();
    for (Character c : entries) if (c.group().equals(group)) result.add(c);
    return List.copyOf(result);
  }
  public synchronized File image(Character c) {
    if (!c.imageName().matches("[A-Za-z0-9_-]+\\.[a-z0-9]+")) throw new IllegalArgumentException();
    return new File(images, c.imageName());
  }

  public synchronized void addGroup(String group) throws IOException, JSONException {
    group = label(group);
    Set<String> next = new LinkedHashSet<>(groups);
    next.add(group);
    commit(next, entries);
  }

  public synchronized void renameGroup(String from, String to) throws IOException, JSONException {
    to = label(to);
    if (!groups.contains(from) || (groups.contains(to) && !from.equals(to))) throw new IllegalArgumentException("分组不存在或重名");
    Set<String> next = new LinkedHashSet<>();
    for (String g : groups) next.add(g.equals(from) ? to : g);
    List<Character> list = new ArrayList<>();
    for (Character c : entries) list.add(c.group().equals(from)
        ? new Character(c.id(), to, c.name(), c.prompt(), c.imageName(), c.sourceEngine(), c.createdAt()) : c);
    commit(next, list);
  }
  public synchronized void deleteGroup(String group) throws IOException, JSONException {
    if (!list(group).isEmpty()) throw new IllegalArgumentException("请先移除分组内的角色");
    Set<String> next = new LinkedHashSet<>(groups);
    next.remove(group);
    commit(next, entries);
  }

  public synchronized Character add(String group, String name, String prompt, File src, String engine)
      throws IOException, JSONException {
    group = label(group);
    name = label(name);
    File copy = copyImage(src);
    Character c = new Character(UUID.randomUUID().toString(), group, name, prompt == null ? "" : prompt,
        copy.getName(), engine == null ? "codex" : engine, System.currentTimeMillis());
    List<Character> list = new ArrayList<>(entries);
    list.add(c);
    Set<String> next = new LinkedHashSet<>(groups);
    next.add(group);
    try { commit(next, list); } catch (IOException | JSONException e) { copy.delete(); throw e; }
    return c;
  }

  public synchronized Character edit(String id, String group, String name, String prompt)
      throws IOException, JSONException {
    Character old = find(id);
    Character c = new Character(id, label(group), label(name), prompt == null ? "" : prompt,
        old.imageName(), old.sourceEngine(), old.createdAt());
    replace(old, c);
    return c;
  }
  public synchronized Character rename(String id, String name) throws IOException, JSONException {
    Character c = find(id);
    return edit(id, c.group(), name, c.prompt());
  }
  public synchronized Character replaceImage(String id, File src) throws IOException, JSONException {
    return replaceImage(id, src, null);
  }

  /** A newly generated/imported image may have a different source than the previous one. */
  public synchronized Character replaceImage(String id, File src, String sourceEngine) throws IOException, JSONException {
    Character old = find(id);
    File copy = copyImage(src);
    Character c = new Character(id, old.group(), old.name(), old.prompt(), copy.getName(),
        sourceEngine == null ? old.sourceEngine() : sourceEngine, old.createdAt());
    try { replace(old, c); } catch (IOException | JSONException e) { copy.delete(); throw e; }
    image(old).delete();
    return c;
  }
  public synchronized void delete(String id) throws IOException, JSONException {
    Character c = find(id);
    List<Character> list = new ArrayList<>(entries);
    list.remove(c);
    commit(groups, list);
    image(c).delete();
  }
  private Character find(String id) {
    for (Character c : entries) if (c.id().equals(id)) return c;
    throw new IllegalArgumentException("角色不存在");
  }
  private void replace(Character old, Character value) throws IOException, JSONException {
    List<Character> list = new ArrayList<>(entries);
    list.set(list.indexOf(old), value);
    Set<String> next = new LinkedHashSet<>(groups);
    next.add(value.group());
    commit(next, list);
  }
  private static String label(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("名称不能为空");
    return value.trim();
  }

  private File copyImage(File src) throws IOException {
    String name = src.getName().toLowerCase(Locale.ROOT);
    String ext = name.substring(name.lastIndexOf('.') + 1);
    if (!Set.of("jpg", "jpeg", "png", "webp", "gif").contains(ext) || !src.isFile())
      throw new IOException("请选择有效的角色图片");
    File dest = new File(images, UUID.randomUUID() + "." + ext);
    try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dest)) {
      if (MediaApi.copyBounded(in, out, Api.MAX_IMAGE) == 0) throw new IOException("图片为空");
    } catch (IOException e) { dest.delete(); throw e; }
    return dest;
  }

  private void commit(Collection<String> nextGroups, List<Character> nextEntries) throws IOException, JSONException {
    Set<String> groupCopy = new LinkedHashSet<>(nextGroups);
    List<Character> entryCopy = new ArrayList<>(nextEntries);
    JSONArray list = new JSONArray();
    for (Character c : entryCopy) list.put(new JSONObject().put("id", c.id()).put("group", c.group())
        .put("name", c.name()).put("prompt", c.prompt()).put("imageName", c.imageName())
        .put("sourceEngine", c.sourceEngine()).put("createdAt", c.createdAt()));
    JSONObject data = new JSONObject().put("groups", new JSONArray(groupCopy)).put("characters", list);
    File part = File.createTempFile("characters-", ".tmp", index.getAbsoluteFile().getParentFile());
    try {
      Files.write(part.toPath(), data.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(part.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally { Files.deleteIfExists(part.toPath()); }
    groups.clear(); groups.addAll(groupCopy);
    entries.clear(); entries.addAll(entryCopy);
  }
}
