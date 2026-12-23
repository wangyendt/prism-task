package com.wayne.prismtask;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.regex.*;
import org.json.*;
import static com.wayne.prismtask.WorkflowProtocol.*;

/** Local-only workflow continuation metadata. Never part of a transport body. */
final class WorkflowHistory {
  private WorkflowHistory() {}
  record Snapshot(JSONObject draft, Map<String, MediaPayload.Slot> files) {}
  private static JSONObject object(JSONObject obj, String key) {
    JSONObject value = obj.optJSONObject(key);
    return value == null ? new JSONObject() : value;
  }
  private static List<JSONObject> objects(JSONArray array) {
    List<JSONObject> result = new ArrayList<>();
    if (array != null) for (int i = 0; i < array.length(); i++) {
      JSONObject obj = array.optJSONObject(i); if (obj != null) result.add(obj);
    }
    return result;
  }
  private static JSONObject text(WorkflowDrafts.TextEngine t) throws JSONException {
    return new JSONObject().put("engine", t.engine).put("model", "codex".equals(t.engine) ? t.codex.model : t.profile)
        .put("manual", t.codex.manual).put("effort", t.codex.effort).put("maxTokens", t.maxTokens).put("thinking", t.thinking)
        .put("systemPrompt", t.systemPrompt).put("twoStage", t.twoStage);
  }
  private static JSONObject video(JSONObject d, WorkflowDrafts.Video v) throws JSONException {
    return d.put("width", v.width).put("height", v.height).put("seed", v.seed)
        .put("upscale", v.upscaleEnabled).put("upscaleMode", v.upscaleMode)
        .put("videoModel", v.videoModel).put("loras", MediaProtocol.toLorasJson(v.loras));
  }
  private static JSONObject story(WorkflowDrafts.Kids k) throws JSONException {
    return video(new JSONObject().put("tab", "kids").put("kidsTab", "story").put("premise", k.premise)
        .put("seconds", k.seconds).put("count",k.shotCount).put("expand", k.expandStory).put("text", text(k.text))
        .put("descriptions", new JSONObject(k.descriptions)), k.video);
  }
  private static Snapshot cast(JSONObject draft, List<DirectorCharacter> chars, boolean director) throws JSONException {
    Map<String, MediaPayload.Slot> files = new LinkedHashMap<>();
    JSONArray list = new JSONArray();
    for (int i = 0; i < chars.size(); i++) {
      DirectorCharacter c = chars.get(i);
      JSONObject item = new JSONObject().put("id", c.id()).put("name", c.name()).put("libraryId", c.libraryId());
      if (c.baseCharacterId() != null && !c.baseCharacterId().isEmpty()) item.put("baseCharacterId", c.baseCharacterId());
      if (director) item.put("slot", "ref" + i);
      else if (c.image() != null && (c.libraryId() == null || c.image().getName().startsWith("reference-"))) {
        String slot = "cast" + i;
        item.put("draftSlot", slot);
        files.put(slot, new MediaPayload.Slot(c.image(), MediaProcessor.normalizeMime(null, c.image().getName())));
      }
      list.put(item);
    }
    return new Snapshot(draft.put("cast", list), Map.copyOf(files));
  }
  static Snapshot script(WorkflowDrafts.Script s) throws JSONException {
    return script(s, s.descriptions);
  }
  static Snapshot script(WorkflowDrafts.Script s, Map<String,String> descriptions) throws JSONException {
    return cast(new JSONObject().put("tab", "script").put("target", s.target).put("premise", s.premise)
        .put("style", s.style).put("seconds", s.seconds).put("count", s.shotCount).put("text", text(s.text))
        .put("descriptions", new JSONObject(descriptions)), s.characters, false);
  }
  static Snapshot kids(WorkflowDrafts.Kids k, List<DirectorCharacter> chars) throws JSONException {
    return kids(k, chars, k.descriptions);
  }
  static Snapshot kids(WorkflowDrafts.Kids k, List<DirectorCharacter> chars, Map<String,String> descriptions) throws JSONException {
    return cast(story(k).put("descriptions", new JSONObject(descriptions)), chars, false);
  }
  /** Reuse saved Codex attachment references rather than persisting the same image twice. */
  static Snapshot grounded(Snapshot snapshot, List<PrismApp.InputImage> images) throws JSONException {
    JSONObject draft = new JSONObject(snapshot.draft().toString());
    Map<String,MediaPayload.Slot> files = new LinkedHashMap<>(snapshot.files());
    JSONArray cast = draft.optJSONArray("cast");
    if (cast != null) for (int i = 0; i < cast.length(); i++) {
      JSONObject item = cast.optJSONObject(i);
      if (item == null) continue;
      String name = scriptReferenceName(i + 1, item.optString("name"));
      if (images.stream().noneMatch(image -> image.name().equals(name))) continue;
      files.remove(item.optString("draftSlot"));
      item.remove("draftSlot"); item.put("slot", name);
    }
    return new Snapshot(draft, Map.copyOf(files));
  }
  static Snapshot withOutline(Snapshot snapshot, ScriptOutline outline) throws JSONException {
    return new Snapshot(new JSONObject(snapshot.draft().toString())
        .put("outline", new JSONObject().put("raw", outline.raw())), snapshot.files());
  }
  static Snapshot director(WorkflowDrafts drafts, List<DirectorCharacter> chars, WorkflowDrafts.Video v) throws JSONException {
    return cast((v == drafts.kids.video ? story(drafts.kids) : video(new JSONObject().put("tab", "director"), v)).put("pictureBinding", "shot"), chars, true);
  }
  static Snapshot character(WorkflowDrafts.Kids k, String group, String name) throws JSONException {
    return character(k.imageSettings(), group, name, k.appearance);
  }
  static Snapshot character(WorkflowDrafts.ImageSettings s, String group, String name, String appearance) throws JSONException {
    return new Snapshot(new JSONObject().put("tab", "kids").put("kidsTab", "library").put("group", group)
        .put("name", name).put("appearance", appearance).put("imageEngine", s.engine()).put("sheetStyle", s.sheetStyle())
        .put("model", s.model()).put("manual", s.manual()).put("effort", s.effort())
        .put("size", s.size()).put("quality", s.quality()).put("imageProfile", s.profile())
        .put("imageWidth", s.width()).put("imageHeight", s.height()).put("imageUpscale", s.upscale())
        .put("imageUpscaleMode", s.upscaleMode()), Map.of());
  }
  static Snapshot discovery(WorkflowDrafts.Kids k) throws JSONException {
    JSONObject draft = character(k, k.group, k.characterName).draft();
    return new Snapshot(draft.put("ipName", k.ipName.trim()).put("ipNotes", k.ipNotes)
        .put("ipCount", k.ipCount).put("discoverText", text(k.discoverText)), Map.of());
  }

  private static String match(String prompt, String regex, String fallback) {
    Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(prompt);
    return m.find() ? m.group(1).trim() : fallback;
  }
  static JSONObject legacy(String prompt) throws JSONException {
    JSONArray cast = new JSONArray();
    Matcher names = Pattern.compile("^\\s*<Picture\\s+(\\d+)>\\s+([^\\r\\n]+)$", Pattern.MULTILINE | Pattern.CASE_INSENSITIVE).matcher(prompt);
    while (names.find()) cast.put(new JSONObject().put("id", "legacy-cast-" + names.group(1)).put("name", names.group(2).trim().split("；外观：", 2)[0]));
    return new JSONObject().put("target", prompt.contains("扩写适合儿童观看") ? "kids" : "director")
        .put("premise", match(prompt, "(?:^|\\n)故事创意[：:][ \\t]*([\\s\\S]*?)(?=\\n(?:风格|参考角色|仅输出)|\\z)", prompt))
        .put("style", match(prompt, "(?:^|\\n)风格[：:][ \\t]*([\\s\\S]*?)(?=\\n(?:参考角色|仅输出)|\\z)", ""))
        .put("seconds", Integer.parseInt(match(prompt, "目标\\s*(\\d+)\\s*秒", "10")))
        .put("count", Integer.parseInt(match(prompt, "使用\\s*(\\d+)\\s*个镜头", "0"))).put("cast", cast);
  }
  static boolean manual(Protocol.Catalog catalog, String model) {
    return model != null && !model.isBlank() && (catalog == null || catalog.find(model) == null);
  }
  private static void text(WorkflowDrafts.TextEngine t, JSONObject draft, PrismApp.Job j,
      JSONObject retry, JSONObject spec, Protocol.Catalog catalog) {
    JSONObject wd = object(draft, "text");
    t.engine = wd.optString("engine", j.usesLlm() ? "llm" : "codex");
    String model = wd.optString("model", retry.optString("model", spec.optString("profile", j.model)));
    t.profile = "llm".equals(t.engine) ? model : "";
    t.codex.model = "codex".equals(t.engine) ? model : "";
    t.codex.effort = wd.optString("effort", retry.optString("effort", j.effort));
    t.codex.manual = manual(catalog, t.codex.model);
    t.maxTokens = wd.optInt("maxTokens", spec.optInt("max_tokens", 2048));
    t.restoredModel = true;
    t.thinking = wd.optBoolean("thinking", spec.optBoolean("enable_thinking"));
    t.systemPrompt = wd.optString("systemPrompt", wd.optString("system",
        retry.optString("instructions", spec.optString("system_prompt", ""))));
    t.twoStage = wd.optBoolean("twoStage", true);
    t.showSystem = !t.systemPrompt.isBlank();
  }
  private static void video(WorkflowDrafts.Video v, JSONObject wd, JSONObject spec, JSONObject body) {
    JSONObject upscale = object(body, "upscale");
    v.width = wd.optInt("width", spec.optInt("width", 832)); v.height = wd.optInt("height", spec.optInt("height", 480));
    v.seed = wd.optString("seed", spec.optString("seed", ""));
    v.upscaleEnabled = wd.optBoolean("upscale", upscale.optBoolean("enabled"));
    v.upscaleMode = wd.optString("upscaleMode", upscale.optString("mode", "restore"));
    String profile = spec.optString("profile");
    v.videoModel = ("director".equals(spec.optString("capability")) ? profile.endsWith("_eros") :
        "h3_eros".equals(wd.optString("videoModel"))) ? "h3_eros" : "h3";
    v.loras.clear();
    v.loras.addAll(MediaProtocol.parseLoraSelections("director".equals(spec.optString("capability")) ?
        spec.optJSONArray("loras") : wd.optJSONArray("loras")));
  }
  static File saved(JSONObject ref, List<File> files, File directory) {
    String name = ref.optString("filename");
    if (!name.matches("reference-[A-Za-z0-9_.-]+")) return null;
    File file = new File(directory, name);
    return files.contains(file) && file.isFile() && !Files.isSymbolicLink(file.toPath()) ? file : null;
  }

  /** Private draft copies; indexed by the original filename, but never read from history again. */
  record StagedReferences(Map<String, File> references, Map<String, File> draftReferences) {
    static final StagedReferences EMPTY = new StagedReferences(Map.of(), Map.of());
    Map<String, MediaPayload.Slot> slots(JSONObject retry, List<String> allowed) {
      Map<String, MediaPayload.Slot> result = new LinkedHashMap<>();
      JSONObject slots = object(retry, "fileSlots");
      for (String slot : allowed) {
        JSONObject ref = slots.optJSONObject(slot);
        if (ref == null) continue;
        File file = references.get(ref.optString("filename"));
        if (file != null) result.put(slot, new MediaPayload.Slot(file, ref.optString("mime")));
      }
      return result;
    }
  }

  /** Called on the IO executor. The returned file is owned by the draft, not the job. */
  static File stageDraftCopy(File dir, File source) {
    File target = null;
    try {
      if (!source.isFile() || Files.isSymbolicLink(source.toPath())) return null;
      if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) return null;
      String name = source.getName();
      int dot = name.lastIndexOf('.');
      target = File.createTempFile("reference-draft-", dot < 0 ? ".bin" : name.substring(dot), dir);
      Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
      return target;
    } catch (IOException e) {
      if (target != null) target.delete();
      return null;
    }
  }

  private static Map<String, File> stageFiles(List<File> files, File history, File cache) {
    Map<String, File> result = new HashMap<>();
    for (File source : files) {
      String name = source.getName();
      if (!name.matches("reference-[A-Za-z0-9_.-]+") || !source.equals(new File(history, name))) continue;
      File copy = stageDraftCopy(cache, source);
      if (copy != null) result.put(name, copy);
    }
    return Map.copyOf(result);
  }

  static StagedReferences stageReferences(PrismApp.Job job, File history, File cache) {
    return new StagedReferences(stageFiles(job.references, history, cache), stageFiles(job.draftReferences, history, cache));
  }

  private static List<DirectorCharacter> restoreCast(WorkflowDrafts d, JSONObject retry,
      JSONArray entries, JSONArray meta, StagedReferences staged, boolean legacy) {
    List<DirectorCharacter> result = new ArrayList<>();
    Map<String, JSONObject> metadata = new HashMap<>();
    for (JSONObject item : objects(meta)) metadata.put(item.optString("id"), item);
    for (JSONObject item : objects(entries)) {
      String id = item.optString("id"), name = item.optString("name");
      JSONObject extra = metadata.getOrDefault(id, item);
      String libId = extra.optString("libraryId", null);
      File image = null;
      for (DirectorCharacter c : d.libraryCharacters) {
        if (c.id().equals(libId) || legacy && c.name().equalsIgnoreCase(name)) {
          if (c.image() != null && c.image().isFile()) { image = c.image(); libId = c.id(); }
          break;
        }
      }
      if (image == null) {
        if (item.has("slot")) {
          String slot = item.optString("slot");
          image = staged.references().get(object(object(retry, "fileSlots"), slot).optString("filename"));
          if (image == null) for (JSONObject ref : objects(retry.optJSONArray("references"))) {
            if (slot.equals(ref.optString("name"))) {
              image = staged.references().get(ref.optString("filename")); break;
            }
          }
        }
        if (image == null && extra.has("draftSlot"))
          image = staged.draftReferences().get(object(object(retry, "draftReferences"), extra.optString("draftSlot")).optString("filename"));
      }
      if (id.isBlank()) id = "cast-" + result.size();
      result.add(new DirectorCharacter(id, name, image, libId, extra.optString("baseCharacterId", null)));
    }
    return result;
  }
  private static void kidsCast(WorkflowDrafts.Kids k, List<DirectorCharacter> cast) {
    k.temporary.clear(); k.temporary.addAll(cast); k.selectedIds.clear();
    for (DirectorCharacter c : cast) k.selectedIds.add(c.id());
  }
  private static void descriptions(Map<String,String> target, JSONObject wd) {
    target.clear();
    JSONObject desc = object(wd, "descriptions");
    for (Iterator<String> it = desc.keys(); it.hasNext();) { String id = it.next(); target.put(id, desc.optString(id)); }
  }
  static boolean canContinueStage2(PrismApp.Job job) {
    return "completed".equals(job.status) && "workflow".equals(job.engine) && "剧本规划".equals(job.task)
        && job.result.opt("text") instanceof String text && !text.isBlank();
  }
  static boolean isWorkflow(PrismApp.Job j) {
    JSONObject retry = j.retrySpec == null ? new JSONObject() : j.retrySpec;
    return "workflow".equals(j.engine) || object(retry, "workflowDraft").length() != 0 ||
        "director".equals(object(object(retry, "body"), "job").optString("capability"));
  }
  static boolean restore(WorkflowDrafts d, PrismApp.Job j, StagedReferences staged, Protocol.Catalog catalog) {
    JSONObject retry = j.retrySpec == null ? new JSONObject() : j.retrySpec;
    JSONObject wd = object(retry, "workflowDraft"), body = object(retry, "body"), spec = object(body, "job");
    if (!isWorkflow(j)) return false;
    String label = j.task, tab = wd.optString("tab"), kidsTab = wd.optString("kidsTab");
    String prompt = retry.optString("prompt", spec.optString("prompt", j.prompt));
    WorkflowDrafts.Kids k = d.kids;
    try {
      if (label.contains("IP 角色发现")) {
        d.tab = "kids"; k.tab = "library";
        k.ipName = wd.optString("ipName", wd.optString("group")); k.group = k.ipName;
        k.ipNotes = wd.optString("ipNotes"); k.ipCount = wd.optInt("ipCount", 6);
        k.sheetStyle = wd.optString("sheetStyle", "expressions");
        text(k.discoverText, new JSONObject().put("text", wd.optJSONObject("discoverText") == null
            ? object(wd, "text") : wd.optJSONObject("discoverText")), j, retry, spec, catalog);
        k.rosterIp = k.ipName; k.roster.clear();
        IpRoster roster = parseIpRoster("completed".equals(j.status) ? j.result.optString("text") : "");
        k.roster.addAll(roster.characters()); k.rosterStyle = roster.style();
        if (wd.has("imageEngine")) {
          k.imageEngine = wd.optString("imageEngine"); k.imageCodex.model = wd.optString("model");
          k.imageCodex.effort = wd.optString("effort", null); k.imageCodex.manual = manual(catalog, k.imageCodex.model);
          k.imageProfile = wd.optString("imageProfile", "flux"); k.imageSize = wd.optString("size", "1024x1024");
          k.imageQuality = wd.optString("quality", "auto"); k.imageWidth = wd.optInt("imageWidth", 1024);
          k.imageHeight = wd.optInt("imageHeight", 1024); k.upscaleEnabled = wd.optBoolean("imageUpscale");
          k.upscaleMode = wd.optString("imageUpscaleMode", "restore");
        }
        return true;
      }
      if ("library".equals(kidsTab) || label.contains("IP 角色")) {
        d.tab = "kids"; k.tab = "library";
        k.group = wd.optString("group", match(prompt, "为「(.*?)」", ""));
        k.ipName = k.group; k.sheetStyle = wd.optString("sheetStyle", "single"); k.manualOpen = true;
        if (!k.ipName.equals(k.rosterIp)) { k.roster.clear(); k.rosterIp = ""; k.rosterStyle = ""; }
        k.characterName = wd.optString("name", match(prompt, "中的角色「(.*?)」", ""));
        k.appearance = wd.optString("appearance", match(prompt, "外观：([\\s\\S]*?)(?:。单角色|\\z)", prompt));
        k.imageEngine = wd.optString("imageEngine", j.usesCodex() ? "codex" : "media");
        k.imageCodex.model = wd.optString("model", retry.optString("model", j.model));
        k.imageCodex.manual = manual(catalog, k.imageCodex.model);
        k.imageCodex.effort = wd.optString("effort", retry.optString("effort", j.effort));
        k.imageSize = wd.optString("size", retry.optString("size", "1024x1024"));
        k.imageQuality = wd.optString("quality", retry.optString("quality", "auto"));
        k.imageProfile = wd.optString("imageProfile", spec.optString("profile", "flux"));
        k.imageWidth = wd.optInt("imageWidth", spec.optInt("width", 1024));
        k.imageHeight = wd.optInt("imageHeight", spec.optInt("height", 1024));
        JSONObject upscale = object(body, "upscale");
        k.upscaleEnabled = wd.optBoolean("imageUpscale", upscale.optBoolean("enabled"));
        k.upscaleMode = wd.optString("imageUpscaleMode", upscale.optString("mode", "restore"));
        return true;
      }
      boolean script = "script".equals(tab) || tab.isBlank() && label.contains("剧本");
      boolean expansion = (j.usesCodex() || j.usesLlm() || canContinueStage2(j)) &&
          ("story".equals(kidsTab) || "kids".equals(tab) && "剧本规划".equals(label) || label.contains("故事扩展") || label.contains("扩展剧情"));
      if (script || expansion) {
        JSONObject legacy = legacy(prompt);
        boolean hasCast = wd.has("cast");
        List<DirectorCharacter> chars = restoreCast(d, retry, hasCast ? wd.optJSONArray("cast") : legacy.optJSONArray("cast"), null, staged, !hasCast);
        String premise = wd.optString("premise", legacy.optString("premise"));
        int seconds = wd.optInt("seconds", legacy.optInt("seconds", 10));
        String raw = "completed".equals(j.status) && !"剧本规划".equals(label) ? j.result.optString("text") : "";
        JSONObject savedOutline = wd.optJSONObject("outline");
        ScriptOutline outline = savedOutline == null ? null : parseScriptOutline(savedOutline.optString("raw"));
        if (script) {
          d.tab = "script"; WorkflowDrafts.Script s = d.script;
          s.target = wd.optString("target", legacy.optString("target")); s.premise = premise;
          s.style = wd.optString("style", legacy.optString("style")); s.seconds = seconds;
          s.shotCount = wd.optInt("count", legacy.optInt("count")); text(s.text, wd, j, retry, spec, catalog);
          s.characters.clear(); s.characters.addAll(chars); descriptions(s.descriptions, wd);
          s.raw = raw; s.parsed = raw.isBlank() ? null : parseGeneratedScript(raw, chars, seconds, outline);
          s.generatedCharacters = List.copyOf(chars); s.generatedDescriptions = Map.copyOf(s.descriptions);
          s.generatedPremise = premise; s.generatedSeconds = seconds;
          s.lastOutline = canContinueStage2(j) ? new WorkflowDrafts.LastOutline(parseScriptOutline(j.result.optString("text")), d.scriptInput(s)) : null;
        } else {
          d.tab = "kids"; k.tab = "story"; k.premise = premise; k.seconds = seconds; k.shotCount = wd.optInt("count",legacy.optInt("count",0)); k.expandStory = true;
          text(k.text, wd, j, retry, spec, catalog); video(k.video, wd, spec, body); kidsCast(k, chars);
          descriptions(k.descriptions, wd); k.clearShots();
          k.lastOutline = canContinueStage2(j) ? new WorkflowDrafts.LastOutline(parseScriptOutline(j.result.optString("text")), d.storyInput(k)) : null;
          if (!raw.isBlank()) { k.parsed = parseGeneratedScript(raw, chars, seconds, outline); k.shots.addAll(k.parsed.shots()); }
        }
        return true;
      }
      if ("director".equals(tab) || "kids".equals(tab) || "director".equals(spec.optString("capability")) || label.contains("导演") || label.contains("小朋友")) {
        boolean kids = "kids".equals(tab) || label.contains("小朋友");
        d.tab = kids ? "kids" : "director";
        JSONArray entries = spec.optJSONArray("characters");
        if (entries == null) entries = wd.optJSONArray("cast");
        List<DirectorCharacter> chars = restoreCast(d, retry, entries, wd.optJSONArray("cast"), staged, false);
        Set<String> ids = new HashSet<>(); for (DirectorCharacter c : chars) ids.add(c.id());
        List<DirectorShot> shots = new ArrayList<>();
        for (JSONObject shot : objects(spec.optJSONArray("shots"))) {
          JSONArray refs = shot.optJSONArray("images");
          if (refs == null) refs = shot.optJSONArray("characterIds");
          List<String> selected = new ArrayList<>();
          if (refs != null) for (int n = 0; n < refs.length(); n++) if (ids.contains(refs.optString(n))) selected.add(refs.optString(n));
          String shotPrompt = shot.optString("prompt");
          List<DirectorCharacter> active = activeCast(chars, selected);
          if ("shot".equals(wd.optString("pictureBinding")) && !active.isEmpty()) shotPrompt = remapPictures(shotPrompt, active, chars);
          shots.add(new DirectorShot(shotPrompt, shot.optInt("frames", 124), selected, shot.optString("transition", "")));
        }
        if (shots.isEmpty()) shots.add(new DirectorShot(prompt, 124, List.of()));
        if (kids) {
          k.tab = "story"; kidsCast(k, chars); descriptions(k.descriptions, wd); k.clearShots(); k.lastOutline = null; k.shots.addAll(shots);
          k.premise = wd.optString("premise", prompt); k.seconds = wd.optInt("seconds", Math.max(1, Math.round(totalFrames(shots)/24f))); k.shotCount = wd.optInt("count",0);
          k.expandStory = wd.optBoolean("expand", true);
          if (wd.has("text")) text(k.text, wd, j, retry, spec, catalog);
          else {
            k.text.engine = "codex"; k.text.profile = ""; k.text.codex.model = ""; k.text.codex.effort = null;
            k.text.codex.manual = false; k.text.maxTokens = 2048; k.text.thinking = false; k.text.restoredModel = false;
            k.text.systemPrompt = ""; k.text.twoStage = true; k.text.showSystem = false;
          }
          video(k.video, wd, spec, body);
        } else {
          d.director.characters.clear(); d.director.characters.addAll(chars);
          d.director.shots.clear(); d.director.shots.addAll(shots); video(d.director, wd, spec, body);
        }
        return true;
      }
    } catch (JSONException | NumberFormatException ignored) { /* Corrupt legacy metadata: use ordinary composer fallback. */ }
    return false;
  }
}
