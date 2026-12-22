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
  public record DirectorShot(String prompt, int frames, List<String> characterIds, String transition) {
    public DirectorShot(String prompt, int frames, List<String> characterIds) {
      this(prompt, frames, characterIds, "");
    }
    public DirectorShot {
      characterIds = List.copyOf(characterIds);
      transition = "continue".equals(transition) || "cut".equals(transition) ? transition : "";
    }
  }
  public record ScriptAsset(String name, String type, String prompt, List<Integer> shots) {
    public ScriptAsset { shots = List.copyOf(shots); }
  }
  /** Turn a script's narrative asset description into a standalone image prompt. */
  public static String buildScriptAssetImagePrompt(String type, String prompt) {
    String cleaned = (prompt == null ? "" : prompt).replaceAll("(?iU)<Picture\\s+[0-9]+>", "")
        .replaceAll("(?U)\\s+", " ").trim();
    if ("scene".equals(type) || "prop".equals(type)) {
      cleaned = cleaned.replaceAll("适合人物[^，、。；;,.!！?？]*|背景虚化[^，、。；;,.!！?？]*|人物居中[^，、。；;,.!！?？]*|作为[^，、。；;,.!！?？]*落座支撑点|供[^，、。；;,.!！?？]*使用", "");
    }
    cleaned = cleaned.replaceAll("(?U)\\s+", " ")
        .replaceAll("(?U)([，、。；;,.!！?？])(?:\\s*[，、。；;,.!！?？])+", "$1")
        .replaceAll("(?U)\\s*([，、。；！？])\\s*", "$1")
        .replaceAll("(?U)^[\\s，、。；;,.!！?？]+|[\\s，、。；;,.!！?？]+$", "");
    String description = cleaned.isEmpty() ? "。" : "：" + cleaned + "。";
    return switch (type == null ? "" : type) {
      case "scene" -> "空镜场景摄影，画面中完全无人、无人物、无动物（empty scene, no people, no person, no characters）" + description + "清晰环境实景，无人物入画，无文字水印。";
      case "prop" -> "纯静物道具独立展示，完全无人、无手、无人物（isolated object only, no people, no hands）" + description + "干净中性背景，无文字水印。";
      case "wardrobe" -> "纯服装/造型参考展示，无文字水印" + description;
      default -> (cleaned.isEmpty() ? "" : cleaned + "，") + "无文字水印。";
    };
  }
  public record ScriptOutline(String raw, boolean structured, String planJson, String bibleText, List<ScriptAsset> assets) {
    public ScriptOutline { assets = List.copyOf(assets); }
  }
  public record ParsedScript(String title, List<DirectorShot> shots, boolean structured,
      String bibleText, List<ScriptAsset> assets, String notes) {
    public ParsedScript(String title, List<DirectorShot> shots, boolean structured) {
      this(title, shots, structured, "", List.of(), "");
    }
    public ParsedScript { shots = List.copyOf(shots); assets = List.copyOf(assets); }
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

  private static final String DIRECTOR_SCRIPT_SYSTEM = """
      你是资深电影分镜导演兼 AI 多镜头视频提示词架构师。把故事写成真正可拍、可剪、可连续生成的画面，而不是文学摘要。
      · 先建立全局连续性圣经 bible：setting 锁定空间布局、门窗方位、人物与道具的位置关系；lighting_palette 锁定光源方向、色温、阴影和色彩；wardrobe_arc 按剧情阶段记录服装、发型、配饰和道具状态的变化；continuity_rules 锁定视线、运动方向、轴线和角色身份。
      · 每一镜必须推进叙事、动作或情绪，安排起承转合、铺垫与回收，后半段不得注水、重复原地走路/微笑/睡觉或无意义循环。时长越长越需要新的事件与可观察变化。
      · 按帧数 / 24 计算每镜秒数：短镜集中一个清晰动作，长镜（≥150 帧，约 6–10 秒）必须有前段起始姿态 → 中段分步动作、眼神和物体运动 → 后段完成姿态或短暂定格，动作数量、幅度和节奏符合真实时间。
      · 每镜 prompt 是自包含的视觉指令：明确景别、构图、摄像机运动，重述必要的空间、光影、服装锚点，说明承接上镜的结束姿势、位置、手中物件和视线，或明确切到新场景。同场景连续镜头使用 transition: continue，仅真正场景或时间跳跃使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。物理逻辑必须成立，例如前扣衫只能从正面解扣、物件不能凭空出现，换装须可追溯。
      · 参考图是身份与外观依据，严格按用户给定的全局 <Picture k> 编号绑定，不能交换、虚构编号或仅写人名；characters 只列本镜所用的已有参考角色。未生成的参考资产不得提前占用编号。
      · 若尚有参考槽位，assets 建议对连贯性最有价值的场景全景、关键道具、阶段造型等独立视觉参考图，附具体可绘制 prompt 和适用镜头号，现有角色与建议资产合计不超过 8。按用户帧数计划输出完整逐镜剧本。
      · assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
      · 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
      · 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
      · 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
      · 居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。
      · 精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。
      只输出严格的单一 JSON 对象（title、bible、assets、shots、notes），不得输出 Markdown、代码围栏或正文之外的解释。
      """.stripTrailing();
  public static String directorScriptSystemPrompt() { return DIRECTOR_SCRIPT_SYSTEM; }
  private static final String KIDS_SCRIPT_SYSTEM = """
      你是温暖明亮的儿童动画分镜导演。用安全、有趣、适龄的情节表现友谊、好奇心与合作，拒绝惊吓、危险模仿和暴力，儿童可以看懂每个可见动作的因果。
      · 先写连续性圣经 bible（setting、lighting_palette、wardrobe_arc、continuity_rules），锁定场景布局、柔和光源与色调、角色体型/毛色/服装及阶段性道具变化。每个变化要有画面依据，不瞬移、不突然换装。
      · 全片有清晰起承转合：引入愿望、遇到温和的小困难、尝试与合作、解决和温暖收束；不重复原地动作或静止微笑来填时长。
      · 按每镜 frames / 24 秒分配动画动作密度，短镜聚焦单一动作，≥150 帧的长镜写出前段姿态 → 中段生动的分步动作与表情/视线 → 后段完成姿态与衔接。每镜重述景别、镜头运动、环境、光影、角色外观与上镜结束状态；同场景连续镜头使用 transition: continue，仅真正场景或时间跳跃使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。
      · 严格用已有全局 <Picture k> 指代参考角色，characters 列本镜所用角色，不新增编号。剩余槽位可建议场景、道具、造型参考资产，附绘图 prompt 和适用镜头号，合计最多 8 槽。
      · assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
      · 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
      · 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
      · 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
      只输出单一严格 JSON 对象（title、bible、assets、shots、notes），不加 Markdown 或其他说明。
      """.stripTrailing();
  public static String kidsScriptSystemPrompt() { return KIDS_SCRIPT_SYSTEM; }
  private static final String IP_ROSTER_SYSTEM = """
      你是动画 IP 角色设定师与概念美术总监。依据可靠的既有作品资料或实际可用的检索工具核实角色名称、身份、作品版本与经典外观；不得声称完成未做的核实，不虚构、不重复、不把不同版本混为一谈。不确定时宁可少列可靠角色。
      把外观转译为可直接绘制的纯视觉描述：物种/体型比例、脸部轮廓、眼睛、发型/毛色、标志性服装的剪裁、颜色与材质、配饰位置、典型表情和姿态。不要用抽象性格或剧情履历代替视觉特征。保持同一 IP 的动画画风及版本一致。
      只输出单一严格 JSON 对象（ip、style、characters，每位含 name、role、appearance），无 Markdown、无额外解释。
      """.stripTrailing();
  public static String ipRosterSystemPrompt() { return IP_ROSTER_SYSTEM; }
  private static final String SCRIPT_OUTLINE_SYSTEM = """
      你是长片分镜的总导演与连续性统筹。此阶段只规划全局圣经和逐幕大纲，不写最终镜头 prompt。先以 bible 的 setting、lighting_palette、wardrobe_arc、continuity_rules 锁定空间、光影、服装阶段、道具状态和物理逻辑。按给定的每镜帧数 / 24 秒设计动作密度，拒绝注水和原地循环，使每幕推进新的事件并衔接上一幕结束状态；长镜规划前、中、后动作，儿童故事必须温暖安全、明确起承转合。同场景连续镜头使用 transition: continue，仅真正场景或时间跳跃使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。
      只使用已有全局 <Picture k> 编号；在剩余槽位内提出真正有用的 assets（场景/道具/造型参考图，含名称、可绘制 prompt、适用镜头号）。acts 必须按时间顺序覆盖全部镜头且区间不重叠、不遗漏；每幕写 shot_range（首尾镜头号，1 起算）、goal、start_state、end_state 和 key_beats（每镜 shot 编号及 beat，说明推进、承接与结束状态）。保持要点精确，给后续逐镜展开留出空间。
      · assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
      · 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
      · 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
      · 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
      · 居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。
      · 精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。
      只输出严格单一 JSON 对象（title、bible、assets、acts），无 Markdown、无额外解释。
      """.stripTrailing();
  public static String scriptOutlineSystemPrompt() { return SCRIPT_OUTLINE_SYSTEM; }
  public static String defaultWorkflowSystemPrompt(String kind) {
    return switch (kind == null ? "" : kind) {
      case "kids" -> KIDS_SCRIPT_SYSTEM;
      case "ip" -> IP_ROSTER_SYSTEM;
      case "outline" -> SCRIPT_OUTLINE_SYSTEM;
      default -> DIRECTOR_SCRIPT_SYSTEM;
    };
  }

  public static String ipRosterPrompt(String ip, String notes, int count) {
    return "整理 IP「" + safe(ip) + "」的主要角色。根据已知资料或可用搜索工具核实角色，不要虚构或重复。列出"
        + (count == 0 ? "4–8" : Integer.toString(count)) + " 位核心角色。\n补充要求：" + safe(notes)
        + "\n外观描述须准确、纯视觉且可直接绘制：种族、体型比例、面部与眼睛、发型或毛色、标志性服装的剪裁与材质、配饰位置、配色、典型神态；标明一致的作品画风，不确定的角色宁可不列。"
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

  public static boolean shouldUseTwoStage(int targetDurationSec, int requestedShots) {
    return targetDurationSec >= 60 || planShotFrames(targetDurationSec, requestedShots).size() >= 8;
  }
  public static int minimumScriptMaxTokens(int seconds, int requestedShots) {
    int count = planShotFrames(seconds, requestedShots).size();
    return seconds >= 150 || count >= 16 ? 16384 : seconds >= 60 || count >= 8 ? 8192 : 0;
  }

  private static String scriptInstruction(boolean kids) {
    return kids ? "扩写适合儿童观看的故事：温暖、有趣、无惊吓或危险模仿，鼓励友谊与合作，清晰起承转合。"
        : "编写连贯的导演分镜剧本。";
  }
  public static String buildDirectorScriptPrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style) {
    return buildDirectorScriptPrompt(premise, characters, seconds, count, style, Map.of());
  }
  public static String buildDirectorScriptPrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, Map<String,String> descriptions) {
    return scriptPrompt(scriptInstruction(false), premise, characters, seconds, count, style, descriptions);
  }
  public static String buildKidsExpansionPrompt(String premise, List<DirectorCharacter> characters,
      int seconds, String style) {
    return buildKidsExpansionPrompt(premise, characters, seconds, 0, style);
  }
  public static String buildKidsExpansionPrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style) {
    return buildKidsExpansionPrompt(premise, characters, seconds, count, style, Map.of());
  }
  public static String buildKidsExpansionPrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, Map<String,String> descriptions) {
    return scriptPrompt(scriptInstruction(true), premise, characters, seconds, count, style, descriptions);
  }

  private static String scriptContext(String instruction, String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, Map<String,String> descriptions) {
    List<Integer> plan = planShotFrames(seconds, count);
    StringBuilder out = new StringBuilder(instruction).append("\n故事创意：").append(safe(premise))
        .append("\n风格：").append(safe(style)).append("\n参考角色（按素材顺序）：\n");
    if (characters.isEmpty()) out.append("无参考角色（不要在 prompt 中写入 <Picture k> 标记，characters 填空数组 []）");
    for (int i = 0; i < characters.size(); i++) {
      DirectorCharacter c = characters.get(i);
      if (i != 0) out.append("\n");
      out.append(pictureTag(i + 1)).append(" ").append(safe(c.name()));
      String description = descriptions.getOrDefault(c.id(), "");
      if (!description.isBlank()) out.append("；外观：").append(safe(description));
    }
    out.append("\n目标 ").append(seconds).append(" 秒，24fps；使用 ").append(plan.size())
        .append(" 个镜头，逐镜帧数 ").append(new JSONArray(plan))
        .append("。仅使用 5+17n 的帧数（39..243），1..120 镜，总帧数 <= 14400。")
        .append("\n逐镜时长预算：");
    for (int i = 0; i < plan.size(); i++) {
      if (i != 0) out.append("；");
      out.append("镜 ").append(i + 1).append("：").append(plan.get(i)).append(" 帧 / ")
          .append(String.format(Locale.ROOT, "%.2f", plan.get(i) / 24d)).append(" 秒");
    }
    return out.append("\n按预算安排动作，长镜写明前→中→后推进，短镜不挤入过多事件；每镜重述必要的视觉锚点与衔接。")
        .append(characters.isEmpty() ? "无参考角色，不要虚构参考图。"
            : "最终必须在每镜 shot.prompt 正文里直接用上方全局编号 <Picture k> 指代已有参考角色，不能只写角色名；characters 只填本镜所用参考角色的名称。若附有参考图片，按图片名称中的编号核对身份和外观。若创意中的角色名与参考角色槽位名称略有出入，以该槽位的 <Picture k> 为唯一规范身份，characters 使用槽位名称，不混用两个名字。")
        .append("\n可建议至多 ").append(Math.max(0, 8 - characters.size()))
        .append(" 张补充资产，assets 每项含 type（scene/prop/wardrobe）、name、prompt（独立可绘制描述）、shots（适用镜头序号数组，1 起算）；未加入的资产仅用自然语言描述，不得预先写成 <Picture k>。assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。").toString();
  }
  static String scriptPrompt(String instruction, String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style) {
    return scriptPrompt(instruction, premise, characters, seconds, count, style, Map.of());
  }
  static String scriptPrompt(String instruction, String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, Map<String,String> descriptions) {
    String subject = characters.size() >= 2 ? "<Picture 1> 和 <Picture 2>" : characters.isEmpty() ? "主角" : "<Picture 1>";
    String example = "中景：" + subject + "承接上镜停在木桌右侧，晨光从画面左侧窗户斜入，保留浅蓝布衣与桌边红色木盒；0–2 秒低头望向盒盖并伸手，2–5 秒缓缓掀盖、视线随盒盖抬起，镜头轻推跟随手部；最后双手扶住盒沿，保持朝向木桌，便于下一镜接手部特写。";
    return scriptContext(instruction, premise, characters, seconds, count, style, descriptions)
        + "\n仅输出一个 JSON 对象，不要 Markdown 或解释：{\"title\":\"...\",\"bible\":{\"setting\":\"...\",\"lighting_palette\":\"...\",\"wardrobe_arc\":\"...\",\"continuity_rules\":[\"...\"]},\"assets\":[],\"shots\":[{\"prompt\":"
        + "\"" + example + "\",\"frames\":158,\"transition\":\"continue\",\"characters\":"
        + new JSONArray(characters.stream().limit(2).map(c -> safe(c.name())).toList()) + "}],\"notes\":\"...\"}"
        + "\n上面的画面仅为约 6.58 秒长镜的密度与衔接写法示例，不是剧情内容或实际镜头数；必须按给定故事、视觉圣经及实际逐镜帧数生成全部镜头。transition 只能为 continue 或 cut。";
  }
  public static String buildScriptOutlinePrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, boolean kids) {
    return buildScriptOutlinePrompt(premise, characters, seconds, count, style, kids, Map.of());
  }
  public static String buildScriptOutlinePrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, boolean kids, Map<String,String> descriptions) {
    return scriptContext(scriptInstruction(kids), premise, characters, seconds, count, style, descriptions)
        + "\n阶段 1：先规划，不展开最终分镜。仅输出 JSON：{\"title\":\"...\",\"bible\":{\"setting\":\"...\",\"lighting_palette\":\"...\",\"wardrobe_arc\":\"...\",\"continuity_rules\":[\"...\"]},\"assets\":[],\"acts\":[{\"shot_range\":[1,3],\"goal\":\"叙事目标\",\"start_state\":\"起始状态\",\"end_state\":\"结束状态\",\"key_beats\":[{\"shot\":1,\"beat\":\"起始姿态、动作推进、结束状态与衔接\"}]}]}。区间示例仅说明格式；按实际计划覆盖每一镜，逐镜 key_beats 不得省略。";
  }
  public static String buildScriptFromOutlinePrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, boolean kids, ScriptOutline outline) {
    return buildScriptFromOutlinePrompt(premise, characters, seconds, count, style, kids, Map.of(), outline);
  }
  public static String buildScriptFromOutlinePrompt(String premise, List<DirectorCharacter> characters,
      int seconds, int count, String style, boolean kids, Map<String,String> descriptions, ScriptOutline outline) {
    return scriptPrompt(scriptInstruction(kids), premise, characters, seconds, count, style, descriptions)
        + "\n阶段 2：以下是阶段 1 的全局圣经、资产与分幕大纲。保留核心故事、锁定的 bible 和 assets，按原帧数预算逐镜展开；不要另起炉灶、漏镜或改变锁定的连续性状态。同场景连续镜头使用 transition: continue，仅真正场景或时间跳跃使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。主动审查并重写大纲中的重复节拍、无依据的空间回退，去重并补齐遗漏的服装与物理过渡步骤；不得脱去用户要求保留的衣物。按目标时长与创意体量自适应扩写或压缩，确保每镜有具体的新视觉推进，不复用相同句子或静态动作/情绪循环。默认全景、中远景或中景，保留头部空间，少量有目的地使用特写，避免切头和连续极端局部特写。居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。最终仍只输出剧本 JSON（不是 acts 大纲）。\n"
        + (outline == null ? "" : outline.structured() ? outline.planJson() : outline.raw());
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

  private static String bibleText(Object value) {
    if (value instanceof JSONObject obj && obj.length() > 0) return obj.toString();
    return value instanceof String str ? str.trim() : "";
  }
  private static List<ScriptAsset> scriptAssets(JSONArray array) {
    if (array == null) return List.of();
    List<ScriptAsset> assets = new ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      JSONObject item = array.optJSONObject(i);
      if (item == null) continue;
      String name = rosterString(item, "name"), prompt = rosterString(item, "prompt");
      if (name.isBlank() || prompt.isBlank()) continue;
      Set<Integer> shots = new LinkedHashSet<>();
      JSONArray indices = item.optJSONArray("shots");
      if (indices != null) for (int j = 0; j < indices.length(); j++) {
        Object value = indices.opt(j);
        if (value instanceof Number n && n.doubleValue() == n.intValue() && n.intValue() > 0)
          shots.add(n.intValue());
      }
      assets.add(new ScriptAsset(name, rosterString(item, "type"), prompt, List.copyOf(shots)));
    }
    return List.copyOf(assets);
  }
  private static String scriptNotes(Object value) {
    if (value instanceof String str) return str;
    List<String> notes = new ArrayList<>();
    if (value instanceof JSONArray array) for (int i = 0; i < array.length(); i++)
      if (array.opt(i) instanceof String str) notes.add(str);
    return String.join("\n", notes);
  }
  public static ScriptOutline parseScriptOutline(String rawText) {
    String raw = safe(rawText).trim();
    JSONObject metadata = null;
    for (int start = raw.indexOf('{'); start >= 0; start = raw.indexOf('{', start + 1)) {
      int end = objectEnd(raw, start);
      if (end < 0) continue;
      try {
        JSONObject obj = new JSONObject(raw.substring(start, end + 1));
        JSONArray acts = obj.optJSONArray("acts");
        String bible = bibleText(obj.opt("bible"));
        JSONArray assets = obj.optJSONArray("assets");
        if (acts != null && acts.length() > 0)
          return new ScriptOutline(raw, true, obj.toString(), bible, scriptAssets(assets));
        if (metadata == null && (!bible.isBlank() || assets != null)) metadata = obj;
      } catch (JSONException ignored) {}
    }
    return new ScriptOutline(raw, false, "", metadata == null ? "" : bibleText(metadata.opt("bible")),
        metadata == null ? List.of() : scriptAssets(metadata.optJSONArray("assets")));
  }
  public static ParsedScript parseGeneratedScript(String rawText, List<DirectorCharacter> characters, int fallbackDurationSec) {
    return parseGeneratedScript(rawText, characters, fallbackDurationSec, null);
  }
  public static ParsedScript parseGeneratedScript(String rawText, List<DirectorCharacter> characters,
      int fallbackDurationSec, ScriptOutline outline) {
    String raw = safe(rawText).trim();
    String fallbackBible = outline == null ? "" : outline.bibleText();
    List<ScriptAsset> fallbackAssets = outline == null ? List.of() : outline.assets();
    // Search balanced objects instead of taking the first and last braces (prose may surround JSON).
    for (int start = raw.indexOf('{'); start >= 0; start = raw.indexOf('{', start + 1)) {
      int end = objectEnd(raw, start);
      if (end < 0) continue;
      try {
        JSONObject object = new JSONObject(raw.substring(start, end + 1));
        JSONArray items = object.optJSONArray("shots");
        if (items == null) continue;
        List<JSONObject> valid = new ArrayList<>();
        for (int i = 0; i < items.length() && valid.size() < MAX_DIRECTOR_SHOTS; i++) {
          JSONObject item = items.optJSONObject(i);
          if (item != null && !rosterString(item, "prompt").isBlank()) valid.add(item);
        }
        if (valid.isEmpty()) continue;
        List<DirectorShot> shots = new ArrayList<>();
        List<Integer> defaults = planShotFrames(fallbackDurationSec, valid.size());
        for (JSONObject item : valid) {
          JSONArray names = item.optJSONArray("characters");
          if (names == null) names = item.optJSONArray("characterIds");
          int frames = snapH3Frames(item.optInt("frames", defaults.get(shots.size())));
          shots.add(parsedShot(rosterString(item, "prompt"), frames, names, characters, rosterString(item, "transition")));
        }
        String bible = bibleText(object.opt("bible"));
        JSONArray assets = object.optJSONArray("assets");
        return new ParsedScript(object.optString("title", "生成剧本"), cap(shots), true,
            bible.isBlank() ? fallbackBible : bible, assets == null ? fallbackAssets : scriptAssets(assets), scriptNotes(object.opt("notes")));
      } catch (JSONException ignored) { /* Try the next object, then text. */ }
    }
    String plain = String.join("\n", Arrays.stream(raw.split("\\R")).filter(line -> !line.trim().startsWith("```")).toList());
    String[] scenes = plain.split("(?m)\\R\\s*\\R|(?m)^\\s*(?:#{1,6}\\s*)?(?:(?:镜头|场景|Shot|Scene)\\s*)?\\d+\\s*[.、:：)）]\\s*");
    List<String> lines = new ArrayList<>();
    for (String scene : scenes) {
      String trimmed = scene.trim();
      if (!trimmed.isBlank()) lines.add(trimmed);
    }
    if (lines.size() > MAX_DIRECTOR_SHOTS) {
      lines.set(MAX_DIRECTOR_SHOTS - 1, String.join("\n", lines.subList(MAX_DIRECTOR_SHOTS - 1, lines.size())));
      lines = new ArrayList<>(lines.subList(0, MAX_DIRECTOR_SHOTS));
    }
    if (lines.isEmpty()) return new ParsedScript("生成剧本", List.of(), false, fallbackBible, fallbackAssets, "");
    List<Integer> plan = planShotFrames(fallbackDurationSec, lines.size());
    List<DirectorShot> shots = new ArrayList<>();
    for (int i = 0; i < lines.size(); i++)
      shots.add(parsedShot(lines.get(i), plan.get(i), null, characters, ""));
    return new ParsedScript("生成剧本（文本整理）", shots, false, fallbackBible, fallbackAssets, "");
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
  static String scriptReferenceName(int k, String name) {
    String value = pictureTag(k) + " " + safe(name);
    int count = value.codePointCount(0, value.length());
    return count <= 200 ? value : value.substring(0, value.offsetByCodePoints(0, 200));
  }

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

  private static DirectorShot parsedShot(String prompt, int frames, JSONArray names, List<DirectorCharacter> cast, String transition) {
    List<String> ids = resolve(names, prompt, cast);
    return new DirectorShot(bindNames(prompt, cast, ids), frames, ids, transition);
  }

  private static List<DirectorShot> cap(List<DirectorShot> shots) {
    List<DirectorShot> result = new ArrayList<>(shots);
    int total = totalFrames(result);
    // Shorten the currently longest shot one lattice step at a time; preserve every scene.
    while (total > MAX_DIRECTOR_FRAMES) {
      int longest = 0;
      for (int i = 1; i < result.size(); i++) if (result.get(i).frames() > result.get(longest).frames()) longest = i;
      DirectorShot s = result.get(longest);
      result.set(longest, new DirectorShot(s.prompt(), s.frames() - 17, s.characterIds(), s.transition()));
      total -= 17;
    }
    return result;
  }

  public static int totalFrames(List<DirectorShot> shots) {
    int total = 0;
    for (DirectorShot shot : shots) total += shot.frames();
    return total;
  }

  public static int netDirectorFrames(List<DirectorShot> shots) {
    int net = totalFrames(shots);
    for (int i = 1; i < shots.size(); i++) if (!"cut".equals(shots.get(i).transition())) net -= 22;
    return net;
  }

  /** One-based shot pairs, matching the desktop display order and eight-pair cap. */
  public record DuplicateShotPair(int first, int second) {}
  private static final Pattern SHOT_SIZE_PREFIX = Pattern.compile(
      "^\\s*(?:大远景|大全景|中远景|中近景|中全景|大特写|远景|全景|中景|近景|特写|广角)\\s*[:：]\\s*");
  private static Set<String> shotGrams(String prompt) {
    String text = SHOT_SIZE_PREFIX.matcher(prompt == null ? "" : prompt).replaceFirst("");
    int[] chars = PICTURE.matcher(text).replaceAll("").toLowerCase(Locale.ROOT)
        .replaceAll("[^\\p{L}\\p{N}\\p{M}]", "").codePoints().toArray();
    Set<String> grams = new HashSet<>();
    if (chars.length >= 12) for (int i = 0; i <= chars.length - 4; i++) grams.add(new String(chars, i, 4));
    return grams;
  }
  public static List<DuplicateShotPair> findDuplicateShots(List<DirectorShot> shots) {
    List<Set<String>> grams = shots.stream().map(s -> shotGrams(s.prompt())).toList();
    List<DuplicateShotPair> pairs = new ArrayList<>();
    for (int i = 0; i < grams.size(); i++) {
      Set<String> a = grams.get(i);
      if (a.isEmpty()) continue;
      for (int j = i + 1; j < grams.size(); j++) {
        Set<String> b = grams.get(j);
        if (b.isEmpty()) continue;
        int shared = 0;
        for (String gram : a) if (b.contains(gram)) shared++;
        if ((double) shared / (a.size() + b.size() - shared) >= 0.65) {
          pairs.add(new DuplicateShotPair(i + 1, j + 1));
          if (pairs.size() == 8) return List.copyOf(pairs);
        }
      }
    }
    return List.copyOf(pairs);
  }
  static String duplicateShotMessage(List<DirectorShot> shots) {
    List<DuplicateShotPair> pairs = findDuplicateShots(shots);
    if (pairs.isEmpty()) return "";
    return "检测到高度重复分镜（" + String.join("、", pairs.stream()
        .map(p -> "镜 " + p.first() + " / " + p.second()).toList())
        + "），建议开启深度思考或切换模型重生成，也可直接微调对应镜头。";
  }

  static List<String> castNames(List<DirectorCharacter> characters) {
    return characters.stream().map(c -> safe(c.name()).strip()).filter(n -> !n.isBlank()).toList();
  }
  // Use UTF-16 selection offsets (the same offsets as EditText).
  record CastNameInsertion(int start, int end, String text) {}
  static CastNameInsertion castNameInsertion(String premise, String name, boolean focused, int start, int end) {
    int length = premise.length();
    if (focused && start >= 0 && end >= 0) {
      return new CastNameInsertion(Math.min(length, Math.min(start, end)), Math.min(length, Math.max(start, end)), name);
    }
    boolean space = length > 0 && !Character.isWhitespace(premise.charAt(length - 1))
        && !Character.isSpaceChar(premise.charAt(length - 1));
    return new CastNameInsertion(length, length, (space ? " " : "") + name);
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
    return buildDirectorJob(characters, shots, width, height, seed, "h3", List.of());
  }

  public static JSONObject buildDirectorJob(List<DirectorCharacter> characters, List<DirectorShot> shots,
      int width, int height, Long seed, String videoModel, List<MediaProtocol.LoraSelection> loras) throws JSONException {
    if (!MediaProtocol.validH3Loras(loras)) throw new IllegalArgumentException("H3 LoRA 须为 0–6 个不同名称，权重 0.0–2.0");
    if (!"h3".equals(videoModel) && !"h3_eros".equals(videoModel)) throw new IllegalArgumentException("视频底模无效");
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
    for (int i = 0; i < shots.size(); i++) {
      DirectorShot shot = shots.get(i);
      if (shot.prompt() == null || shot.prompt().isBlank()) throw new IllegalArgumentException("请填写每个镜头的画面描述");
      if (!ids.containsAll(shot.characterIds())) throw new IllegalArgumentException("镜头包含未添加的角色");
      JSONObject item = new JSONObject().put("prompt", safe(bindDirectorPrompt(shot.prompt(), characters, shot.characterIds()))).put("frames", shot.frames());
      if ("cut".equals(shot.transition())) item.put("transition", "cut");
      else if (i > 0) item.put("transition", "continue");
      if (!characters.isEmpty()) item.put("images", new JSONArray(new LinkedHashSet<>(shot.characterIds())));
      scenes.put(item);
    }
    String profile = characters.isEmpty() ? "h3md" : "h3md_ref";
    if ("h3_eros".equals(videoModel)) profile += "_eros";
    JSONObject job = new JSONObject().put("capability", "director")
        .put("profile", profile).put("width", width).put("height", height)
        .put("shots", scenes);
    if (!characters.isEmpty()) job.put("characters", refs);
    if (seed != null) job.put("seed", seed);
    if (!loras.isEmpty()) job.put("loras", MediaProtocol.toLorasJson(loras));
    return job;
  }
}
