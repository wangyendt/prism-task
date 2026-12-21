package com.wayne.prismtask;

import java.io.File;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Pure director/storyboard wire contract; no Android dependencies. */
public final class WorkflowProtocol {
  private WorkflowProtocol() {}
  public static final int MAX_DIRECTOR_SHOTS = 120, MAX_DIRECTOR_FRAMES = 14400, MAX_DIRECTOR_SECONDS = 600;
  public record DirectorCharacter(String id, String name, File image, String libraryId) {}
  public record DirectorShot(String prompt, int frames, List<String> characterIds) {
    public DirectorShot { characterIds = List.copyOf(characterIds); }
  }
  public record ParsedScript(String title, List<DirectorShot> shots, boolean structured) {
    public ParsedScript { shots = List.copyOf(shots); }
  }
  public static final class IpCandidate {
    public final String id;
    public String name, role, appearance;
    public boolean selected = true;
    public IpCandidate(String id, String name, String role, String appearance) {
      this.id = id; this.name = name; this.role = role; this.appearance = appearance;
    }
    public IpCandidate copy() { return new IpCandidate(id, name, role, appearance); }
  }
  public record IpRoster(String ip, String style, List<IpCandidate> characters, boolean structured) {
    public IpRoster { characters = List.copyOf(characters); }
  }

  public static String ipRosterPrompt(String ip, String notes, int count) {
    return "整理 IP「" + safe(ip) + "」的主要角色。根据已知资料或可用搜索工具核实角色，不要虚构或重复。列出"
        + (count == 0 ? "4–8" : Integer.toString(count)) + " 位核心角色。\n补充要求：" + safe(notes)
        + "\n外观描述应简洁、生动、适合生成参考图：种族、体型、发型或毛色、标志性服装、配饰、配色、神态。"
        + "仅输出严格 JSON，不要 Markdown 或解释：{\"ip\":\"...\",\"style\":\"...\",\"characters\":[{\"name\":\"中文名（可选英文名）\",\"role\":\"定位/身份\",\"appearance\":\"详细视觉外观\"}]}";
  }

  private static String rosterString(JSONObject item, String key) {
    Object value = item.opt(key);
    return value instanceof String s ? s.trim() : "";
  }
  private static void addCandidate(List<IpCandidate> list, Set<String> seen, String name, String role, String appearance) {
    name = name.trim();
    String key = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC)
        .toLowerCase(Locale.ROOT).replaceAll("(?U)\\s+", "");
    if (key.isEmpty() || list.size() >= 12 || !seen.add(key)) return;
    list.add(new IpCandidate("ip-" + list.size(), name, role.trim(), appearance.trim()));
  }
  public static IpRoster parseIpRoster(String rawText) {
    String raw = safe(rawText);
    List<IpCandidate> list = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (int start = raw.indexOf('{'); start >= 0; start = raw.indexOf('{', start + 1)) {
      int end = objectEnd(raw, start);
      if (end < 0) continue;
      try {
        JSONObject obj = new JSONObject(raw.substring(start, end + 1));
        JSONArray items = obj.optJSONArray("characters");
        if (items == null) continue;
        for (int i = 0; i < items.length() && list.size() < 12; i++) {
          JSONObject item = items.optJSONObject(i);
          if (item != null) addCandidate(list, seen, rosterString(item, "name"), rosterString(item, "role"), rosterString(item, "appearance"));
        }
        return new IpRoster(rosterString(obj, "ip"), rosterString(obj, "style"), list, true);
      } catch (JSONException ignored) { /* Try the next object. */ }
    }
    Pattern row = Pattern.compile("^\\s*(?:\\d+\\s*[.、)）]|[-*•])?\\s*\\**([^：:\\r\\n]{1,80}?)\\**\\s*[：:]\\s*\\**(.+?)\\s*$");
    for (String line : raw.split("\\R")) {
      Matcher m = row.matcher(line);
      if (m.matches() && !m.group(1).matches("^[{\\[`].*"))
        addCandidate(list, seen, m.group(1).replaceAll("\\*+$", ""), "", m.group(2));
    }
    return new IpRoster("", "", list, false);
  }

  public static int snapH3Frames(int frames) {
    return 39 + 17 * (int)Math.round((Math.max(39, Math.min(243, frames)) - 39) / 17d);
  }

  /** For a fixed shot count, every achievable total is 39*k + 17*n.
   * Auto mode balances duration accuracy and shot length (roughly four seconds for short clips, ten for long stories). */
  public static List<Integer> planShotFrames(int targetDurationSec, int requestedShots) {
    long target = Math.max(39L, Math.min(MAX_DIRECTOR_FRAMES, 24L * Math.max(5, Math.min(MAX_DIRECTOR_SECONDS, targetDurationSec))));
    int preferred = Math.max(1, Math.min(MAX_DIRECTOR_SHOTS, (int)Math.round(target / (targetDurationSec > 30 ? 230d : 96d))));
    int first = requestedShots <= 0 ? 1 : Math.max(1, Math.min(MAX_DIRECTOR_SHOTS, requestedShots));
    int last = requestedShots <= 0 ? MAX_DIRECTOR_SHOTS : first;
    int count = first, steps = 0;
    long error = Long.MAX_VALUE;
    for (int k = first; k <= last; k++) {
      int n = (int)Math.round((target - 39L * k) / 17d);
      n = Math.max(0, Math.min(Math.min(12 * k, (MAX_DIRECTOR_FRAMES - 39 * k) / 17), n));
      long delta = Math.abs(target - (39L * k + 17L * n)) + (targetDurationSec > 30 ? 2L * Math.abs(k - preferred) : 0);
      if (delta < error || delta == error && Math.abs(k - preferred) < Math.abs(count - preferred)) {
        count = k; steps = n; error = delta;
      }
    }
    List<Integer> result = new ArrayList<>();
    for (int i = 0; i < count; i++) result.add(39 + 17 * (steps / count + (i < steps % count ? 1 : 0)));
    return List.copyOf(result);
  }

  public static String buildDirectorScriptPrompt(String premise, List<DirectorCharacter> characters,
      int targetDurationSec, int shotCount, String styleNotes) {
    return scriptPrompt("编写连贯的导演分镜剧本。", premise, characters, targetDurationSec, shotCount, styleNotes);
  }

  public static String buildKidsExpansionPrompt(String storyIdea, List<DirectorCharacter> characters,
      int targetDurationSec, String styleNotes) {
    return buildKidsExpansionPrompt(storyIdea,characters,targetDurationSec,0,styleNotes);
  }
  public static String buildKidsExpansionPrompt(String storyIdea, List<DirectorCharacter> characters,
      int targetDurationSec, int count, String styleNotes) {
    return scriptPrompt("扩写适合儿童观看的故事：温暖、有趣、无惊吓或危险模仿，鼓励友谊与合作。"
        + "用生动的动画动作、明确的场景和简单的起承转合串联故事。", storyIdea, characters,
        targetDurationSec, count, styleNotes);
  }

  static String scriptPrompt(String instruction, String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style) {
    List<Integer> plan = planShotFrames(seconds, count);
    StringBuilder out = new StringBuilder(instruction).append("\n故事创意：").append(safe(premise))
        .append("\n风格：").append(safe(style)).append("\n参考角色（按素材顺序）：\n");
    if (characters.isEmpty()) out.append("无参考角色（不要在 prompt 中写入 <Picture k> 标记，characters 填空数组 []）\n");
    for (int i = 0; i < characters.size(); i++) {
      DirectorCharacter c = characters.get(i);
      out.append("<Picture ").append(i + 1).append("> ").append(safe(c.name())).append("\n");
    }
    out.append("仅输出一个 JSON 对象，不要 Markdown 或解释：")
        .append("{\"title\":\"...\",\"shots\":[{\"prompt\":\"...\",\"frames\":124,\"characters\":[\"<name>\"]}],\"notes\":\"...\"}")
        .append("\n目标 ").append(seconds).append(" 秒，24fps；使用 ").append(plan.size())
        .append(" 个镜头，建议逐镜帧数 ").append(plan)
        .append("。仅使用 5+17n 的帧数（39..243），1..120 镜，总帧数 <= 14400。")
        .append("\n每镜简洁描述可见动作、景别、构图、环境和镜头运动；保持角色外观与场景连续。")
        .append(characters.isEmpty() ? "无参考角色，不要虚构参考图。" : "必须在每镜 shot.prompt 正文里直接用上方全局编号 <Picture k> 指代参考角色，不能只写角色名！characters 只填本镜出现的参考角色名称。示例："
            + (characters.size() >= 2 ? "\"prompt\":\"中景：<Picture 1> 和 <Picture 2> 在柔和光线下慢慢靠近。\"" : "\"prompt\":\"中景：<Picture 1> 在柔和光线下慢慢走近。\""));
    return out.toString();
  }

  public static String buildIpCharacterPrompt(String ipGroup, String characterName, String appearanceNotes) {
    return buildIpCharacterPrompt(ipGroup, characterName, appearanceNotes, "single", false);
  }
  public static String buildIpCharacterPrompt(String ipGroup, String characterName, String appearanceNotes, String sheetStyle, boolean hasReference) {
    return buildIpCharacterPrompt(ipGroup, characterName, appearanceNotes, sheetStyle, hasReference, "media");
  }

  public static String buildIpCharacterPrompt(String ipGroup, String characterName, String appearanceNotes, String sheetStyle, boolean hasReference, String engine) {
    String layout = switch (sheetStyle) {
      case "turnaround" -> "同一角色的多角度三视图：正面、侧面、背面正交全身视图并排，体型比例、服装和颜色完全一致，干净的中性摄影棚背景。";
      case "expressions" -> "宽幅 16:9 多角度 + 多表情图鉴：左侧三分之一为全身正面中性姿势，右侧三分之二为整齐的 2×3 六格特写（正面、左/右三分之四视角），开心微笑、兴奋、惊讶、坚定、好奇、大笑；同一角色、发型、服装、颜色完全一致，细白色分隔线。";
      default -> "单角色全身正面或三分之四视角，清晰轮廓，稳定比例，纯净背景。";
    };
    String identity = "codex".equals(engine) && appearanceNotes != null && !appearanceNotes.isBlank()
        ? "绘制一张角色参考设定图。外观特征："
        : "为「" + safe(ipGroup) + "」中的角色「" + safe(characterName) + "」绘制一致的角色参考设定图。 外观：";
    return identity + safe(appearanceNotes) + "。" + layout
        + "均匀柔光，无文字、标签、数字、标志、水印或其他人物，适合后续视频参考。"
        + (hasReference ? "以附带参考图片为唯一身份依据，严格保留原图的面部特征、体型比例、发型/毛色、服饰和配色，不改变角色身份。" : "");
  }

  static String safe(String value) {
    return value == null ? "" : value.replaceAll("(?i)L" + "20", "媒体");
  }

  public static ParsedScript parseGeneratedScript(String rawText, List<DirectorCharacter> characters, int fallbackDurationSec) {
    String raw = safe(rawText).trim();
    // Search balanced objects instead of taking the first and last braces (prose may surround JSON).
    for (int start = raw.indexOf('{'); start >= 0; start = raw.indexOf('{', start + 1)) {
      int end = objectEnd(raw, start);
      if (end < 0) continue;
      try {
        JSONObject object = new JSONObject(raw.substring(start, end + 1));
        JSONArray items = object.optJSONArray("shots");
        if (items == null) continue;
        List<DirectorShot> shots = new ArrayList<>();
        List<Integer> defaults = planShotFrames(fallbackDurationSec, Math.min(MAX_DIRECTOR_SHOTS, items.length()));
        for (int i = 0; i < items.length() && shots.size() < MAX_DIRECTOR_SHOTS; i++) {
          JSONObject item = items.optJSONObject(i);
          if (item == null) continue;
          String prompt = item.optString("prompt", "").trim();
          if (prompt.isEmpty()) continue;
          JSONArray names = item.optJSONArray("characters");
          if (names == null) names = item.optJSONArray("characterIds");
          int frames = snapH3Frames(item.optInt("frames", defaults.get(shots.size())));
          shots.add(parsedShot(prompt, frames, names, characters));
        }
        if (!shots.isEmpty()) return new ParsedScript(object.optString("title", "生成剧本"), cap(shots), true);
      } catch (JSONException ignored) { /* Try the next object, then text. */ }
    }
    if (raw.isBlank()) return new ParsedScript("生成剧本", List.of(), false);
    String[] scenes = raw.split("(?m)\\R\\s*\\R|(?m)^\\s*(?:(?:镜头|场景|Shot|Scene)\\s*)?\\d+\\s*[.、:：)）]\\s*");
    List<String> lines = new ArrayList<>();
    for (String scene : scenes) {
      String trimmed = scene.trim();
      if (!trimmed.isBlank() && !trimmed.matches("```(?:\\w+)?")) lines.add(trimmed);
    }
    if (lines.size() > MAX_DIRECTOR_SHOTS) {
      lines.set(MAX_DIRECTOR_SHOTS - 1, String.join("\n", lines.subList(MAX_DIRECTOR_SHOTS - 1, lines.size())));
      lines = new ArrayList<>(lines.subList(0, MAX_DIRECTOR_SHOTS));
    }
    if (lines.isEmpty()) return new ParsedScript("生成剧本", List.of(), false);
    List<Integer> plan = planShotFrames(fallbackDurationSec, lines.size());
    List<DirectorShot> shots = new ArrayList<>();
    for (int i = 0; i < lines.size(); i++)
      shots.add(parsedShot(lines.get(i), plan.get(i), null, characters));
    return new ParsedScript("生成剧本（文本整理）", shots, false);
  }

  private static int objectEnd(String raw, int start) {
    boolean quoted = false, escaped = false;
    int depth = 0;
    for (int i = start; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (quoted) {
        if (escaped) escaped = false;
        else if (c == '\\') escaped = true;
        else if (c == '"') quoted = false;
      } else if (c == '"') quoted = true;
      else if (c == '{') depth++;
      else if (c == '}' && --depth == 0) return i;
    }
    return -1;
  }

  private static List<String> resolve(JSONArray values, String prompt, List<DirectorCharacter> characters) {
    Set<String> ids = new LinkedHashSet<>();
    for (int i = 0; i < characters.size(); i++) {
      DirectorCharacter c = characters.get(i);
      String picture = "<Picture " + (i + 1) + ">";
      if (values != null) {
        for (int j = 0; j < values.length(); j++) {
          String v = values.optString(j).trim();
          if (v.equalsIgnoreCase(c.id()) || v.equalsIgnoreCase(c.name()) || v.equalsIgnoreCase(picture))
            ids.add(c.id());
        }
      }
      if (prompt.contains(picture) || mentionsName(prompt, c.name())) ids.add(c.id());
    }
    return List.copyOf(ids);
  }

  private static final Pattern PICTURE = Pattern.compile("<Picture\\s+(\\d+)>", Pattern.CASE_INSENSITIVE);
  static String pictureTag(int k) { return "<Picture " + k + ">"; }

  private static Pattern namePattern(String name) {
    if (name == null || name.isBlank()) return null;
    String literal = Pattern.quote(name);
    return name.chars().allMatch(ch -> ch <= 127)
        ? Pattern.compile("(?<![A-Za-z0-9_])" + literal + "(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE)
        : Pattern.compile(literal);
  }

  private static boolean mentionsName(String prompt, String name) {
    Pattern pattern = namePattern(name);
    if (pattern == null) return false;
    for (String part : PICTURE.split(prompt)) if (pattern.matcher(part).find()) return true;
    return false;
  }

  private static String bindNames(String prompt, List<DirectorCharacter> cast, List<String> ids) {
    for (int i = 0; i < cast.size(); i++) {
      DirectorCharacter c = cast.get(i);
      String tag = pictureTag(i + 1);
      if (!ids.contains(c.id()) || prompt.contains(tag)) continue;
      Pattern pattern = namePattern(c.name());
      if (pattern == null) continue;
      // Only replace prose, never parts of existing Picture markers.
      Matcher pictures = PICTURE.matcher(prompt);
      StringBuilder out = new StringBuilder();
      int start = 0;
      while (pictures.find()) {
        out.append(pattern.matcher(prompt.substring(start, pictures.start())).replaceAll(tag)).append(pictures.group());
        start = pictures.end();
      }
      prompt = out.append(pattern.matcher(prompt.substring(start)).replaceAll(tag)).toString();
    }
    return prompt;
  }

  static List<DirectorCharacter> activeCast(List<DirectorCharacter> cast, List<String> shotCharacterIds) {
    List<DirectorCharacter> active = new ArrayList<>();
    for (String id : new LinkedHashSet<>(shotCharacterIds)) {
      for (DirectorCharacter c : cast) if (Objects.equals(c.id(), id)) { active.add(c); break; }
    }
    return active;
  }

  /** The storyboard uses global cast numbers; only the submitted copy uses shot-local numbers. */
  public static String bindDirectorPrompt(String prompt, List<DirectorCharacter> cast, List<String> shotCharacterIds) {
    if (cast.isEmpty() || shotCharacterIds.isEmpty()) return prompt;
    List<DirectorCharacter> active = activeCast(cast, shotCharacterIds);
    prompt = bindNames(remapPictures(prompt, cast, active), active, active.stream().map(DirectorCharacter::id).toList());
    List<String> missing = new ArrayList<>();
    for (int i = 0; i < active.size(); i++) if (!prompt.contains(pictureTag(i + 1))) missing.add(pictureTag(i + 1));
    return missing.isEmpty() ? prompt : "本镜参考人物：" + String.join("、", missing) + "。" + prompt;
  }

  static String bindingHint(DirectorShot shot, List<DirectorCharacter> cast) {
    List<String> missing = new ArrayList<>();
    for (int i = 0; i < cast.size(); i++) {
      DirectorCharacter c = cast.get(i);
      if (shot.characterIds().contains(c.id()) && !shot.prompt().contains(pictureTag(i + 1)))
        missing.add(c.name() + " → " + pictureTag(i + 1));
    }
    return missing.isEmpty() ? "" : "提交时自动绑定：" + String.join("、", missing) + "（按本镜出场顺序重新编号）";
  }

  private static DirectorShot parsedShot(String prompt, int frames, JSONArray names, List<DirectorCharacter> cast) {
    List<String> ids = resolve(names, prompt, cast);
    return new DirectorShot(bindNames(prompt, cast, ids), frames, ids);
  }

  private static List<DirectorShot> cap(List<DirectorShot> shots) {
    List<DirectorShot> result = new ArrayList<>(shots);
    int total = totalFrames(result);
    // Shorten the currently longest shot one lattice step at a time; preserve every scene.
    while (total > MAX_DIRECTOR_FRAMES) {
      int longest = 0;
      for (int i = 1; i < result.size(); i++) if (result.get(i).frames() > result.get(longest).frames()) longest = i;
      DirectorShot s = result.get(longest);
      result.set(longest, new DirectorShot(s.prompt(), s.frames() - 17, s.characterIds()));
      total -= 17;
    }
    return result;
  }

  public static int totalFrames(List<DirectorShot> shots) {
    int total = 0;
    for (DirectorShot shot : shots) total += shot.frames();
    return total;
  }

  /** Picture badges follow cast order. Removing a cast member must not silently
   * retarget an existing marker to a different person. */
  static String remapPictures(String prompt, List<DirectorCharacter> before, List<DirectorCharacter> after) {
    Matcher matcher = PICTURE.matcher(prompt);
    StringBuffer out = new StringBuffer();
    while (matcher.find()) {
      String replacement = matcher.group();
      try {
        int index = Integer.parseInt(matcher.group(1)) - 1;
        if (index >= 0 && index < before.size()) {
          DirectorCharacter old = before.get(index);
          replacement = old.name();
          for (int i = 0; i < after.size(); i++) if (after.get(i).id().equals(old.id())) {
            replacement = "<Picture " + (i + 1) + ">"; break;
          }
        }
      } catch (NumberFormatException ignored) {}
      matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  public static JSONObject buildDirectorJob(List<DirectorCharacter> characters, List<DirectorShot> shots,
      int width, int height, Long seed) throws JSONException {
    if (characters.size() > 8) throw new IllegalArgumentException("最多八位参考角色");
    if (!MediaProtocol.validDirectorFrames(shots.stream().mapToInt(DirectorShot::frames).toArray()))
      throw new IllegalArgumentException("请选择 1–120 个有效镜头，合计不超过 14,400 帧");
    if (!MediaProtocol.validDimensions(width, height)) throw new IllegalArgumentException("画面尺寸不符合要求");
    Set<String> ids = new HashSet<>();
    JSONArray refs = new JSONArray(), scenes = new JSONArray();
    for (int i = 0; i < characters.size(); i++) {
      DirectorCharacter c = characters.get(i);
      if (c.id() == null || c.id().isBlank() || !ids.add(c.id()) || c.name() == null || c.name().isBlank() || c.image() == null)
        throw new IllegalArgumentException("每位角色需要唯一 ID、名称与参考图片");
      refs.put(new JSONObject().put("id", c.id()).put("name", safe(c.name())).put("slot", "ref" + i));
    }
    for (DirectorShot shot : shots) {
      if (shot.prompt() == null || shot.prompt().isBlank()) throw new IllegalArgumentException("请填写每个镜头的画面描述");
      if (!ids.containsAll(shot.characterIds())) throw new IllegalArgumentException("镜头包含未添加的角色");
      JSONObject item = new JSONObject().put("prompt", safe(bindDirectorPrompt(shot.prompt(), characters, shot.characterIds()))).put("frames", shot.frames());
      if (!characters.isEmpty()) item.put("images", new JSONArray(new LinkedHashSet<>(shot.characterIds())));
      scenes.put(item);
    }
    JSONObject job = new JSONObject().put("capability", "director")
        .put("profile", characters.isEmpty() ? "h3md" : "h3md_ref").put("width", width).put("height", height)
        .put("shots", scenes);
    if (!characters.isEmpty()) job.put("characters", refs);
    if (seed != null) job.put("seed", seed);
    return job;
  }
}
