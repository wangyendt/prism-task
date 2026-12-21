package com.wayne.prismtask;

import java.io.File;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Pure director/storyboard wire contract; no Android dependencies. */
public final class WorkflowProtocol {
  private WorkflowProtocol() {}
  public record DirectorCharacter(String id, String name, File image, String libraryId) {}
  public record DirectorShot(String prompt, int frames, List<String> characterIds) {
    public DirectorShot { characterIds = List.copyOf(characterIds); }
  }
  public record ParsedScript(String title, List<DirectorShot> shots, boolean structured) {
    public ParsedScript { shots = List.copyOf(shots); }
  }

  public static int snapH3Frames(int frames) {
    return 39 + 17 * (int)Math.round((Math.max(39, Math.min(243, frames)) - 39) / 17d);
  }

  /** For a fixed shot count, every achievable total is 39*k + 17*n.
   * Auto mode chooses the closest total, preferring roughly four-second shots. */
  public static List<Integer> planShotFrames(int targetDurationSec, int requestedShots) {
    long target = Math.max(39L, Math.min(500L, 24L * targetDurationSec));
    int preferred = Math.max(1, Math.min(6, (int)Math.round(target / 96d)));
    int first = requestedShots <= 0 ? 1 : Math.max(1, Math.min(6, requestedShots));
    int last = requestedShots <= 0 ? 6 : first;
    int count = first, steps = 0;
    long error = Long.MAX_VALUE;
    for (int k = first; k <= last; k++) {
      int n = (int)Math.round((target - 39L * k) / 17d);
      n = Math.max(0, Math.min(Math.min(12 * k, (500 - 39 * k) / 17), n));
      long delta = Math.abs(target - (39L * k + 17L * n));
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
    return scriptPrompt("扩写适合儿童观看的故事：温暖、有趣、无惊吓或危险模仿，鼓励友谊与合作。"
        + "用生动的动画动作、明确的场景和简单的起承转合串联故事。", storyIdea, characters,
        targetDurationSec, 0, styleNotes);
  }

  static String scriptPrompt(String instruction, String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style) {
    List<Integer> plan = planShotFrames(seconds, count);
    StringBuilder out = new StringBuilder(instruction).append("\n故事创意：").append(safe(premise))
        .append("\n风格：").append(safe(style)).append("\n参考角色（按素材顺序）：\n");
    for (int i = 0; i < characters.size(); i++) {
      DirectorCharacter c = characters.get(i);
      out.append("<Picture ").append(i + 1).append("> ").append(safe(c.name())).append("\n");
    }
    out.append("仅输出一个 JSON 对象，不要 Markdown 或解释：")
        .append("{\"title\":\"...\",\"shots\":[{\"prompt\":\"...\",\"frames\":124,\"characters\":[\"<name>\"]}],\"notes\":\"...\"}")
        .append("\n目标 ").append(seconds).append(" 秒，24fps；使用 ").append(plan.size())
        .append(" 个镜头，建议逐镜帧数 ").append(plan)
        .append("。仅使用 5+17n 的帧数（39..243），1..6 镜，总帧数 <= 500。")
        .append("\n每镜简洁描述可见动作、景别、构图、环境和镜头运动；保持角色外观与场景连续。")
        .append("使用角色名称及对应 <Picture k> 标记（上方编号），characters 只填本镜出现的参考角色名称；")
        .append("无参考角色时填空数组，不要虚构参考图。");
    return out.toString();
  }

  public static String buildIpCharacterPrompt(String ipGroup, String characterName, String appearanceNotes) {
    return "为「" + safe(ipGroup) + "」中的角色「" + safe(characterName) + "」绘制一致的角色参考设定图。"
        + " 外观：" + safe(appearanceNotes)
        + "。单角色全身正面或三分之四视角，清晰轮廓、稳定比例、辨识度高的服饰与色彩，"
        + "均匀柔光、纯净背景、无文字、水印或其他人物，适合后续视频参考。";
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
        List<Integer> defaults = planShotFrames(fallbackDurationSec, Math.min(6, items.length()));
        for (int i = 0; i < items.length() && shots.size() < 6; i++) {
          JSONObject item = items.optJSONObject(i);
          if (item == null) continue;
          String prompt = item.optString("prompt", "").trim();
          if (prompt.isEmpty()) continue;
          JSONArray names = item.optJSONArray("characters");
          if (names == null) names = item.optJSONArray("characterIds");
          int frames = snapH3Frames(item.optInt("frames", defaults.get(shots.size())));
          shots.add(new DirectorShot(prompt, frames, resolve(names, prompt, characters)));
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
    if (lines.size() > 6) {
      lines.set(5, String.join("\n", lines.subList(5, lines.size())));
      lines = new ArrayList<>(lines.subList(0, 6));
    }
    if (lines.isEmpty()) return new ParsedScript("生成剧本", List.of(), false);
    List<Integer> plan = planShotFrames(fallbackDurationSec, lines.size());
    List<DirectorShot> shots = new ArrayList<>();
    for (int i = 0; i < lines.size(); i++)
      shots.add(new DirectorShot(lines.get(i), plan.get(i), resolve(null, lines.get(i), characters)));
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
      } else if (prompt.contains(picture) || !c.name().isBlank()
          && prompt.toLowerCase(Locale.ROOT).contains(c.name().toLowerCase(Locale.ROOT))) ids.add(c.id());
    }
    return List.copyOf(ids);
  }

  private static List<DirectorShot> cap(List<DirectorShot> shots) {
    List<DirectorShot> result = new ArrayList<>(shots);
    int total = totalFrames(result);
    // Shorten the currently longest shot one lattice step at a time; preserve every scene.
    while (total > 500) {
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
    Matcher matcher = Pattern.compile("<Picture\\s+(\\d+)>", Pattern.CASE_INSENSITIVE).matcher(prompt);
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
      throw new IllegalArgumentException("请选择 1–6 个有效镜头，合计不超过 500 帧");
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
      JSONObject item = new JSONObject().put("prompt", safe(shot.prompt())).put("frames", shot.frames());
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
