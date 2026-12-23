package com.wayne.prismtask;

import java.io.File;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** Pure director/storyboard wire contract; no Android dependencies. */
public final class WorkflowProtocol {
  private WorkflowProtocol() {}
  public static final int MAX_DIRECTOR_SHOTS = 120, MAX_DIRECTOR_FRAMES = 14400, MAX_DIRECTOR_SECONDS = 600;
  public record DirectorCharacter(String id, String name, File image, String libraryId, String baseCharacterId) {
    public DirectorCharacter(String id, String name, File image, String libraryId) {
      this(id, name, image, libraryId, null);
    }
  }
  public record ContinuityAction(String type, int shotIndex, String value) {}
  public record ContinuityFinding(String level, String code, int shotIndex, String message, ContinuityAction action) {}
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
  public static String buildWardrobeVariantPrompt(String baseName, String variantDescription) {
    return "以参考图中的「" + (baseName == null ? "" : baseName.trim()) + "」为唯一主体进行图生图编辑。严格保持完全相同的脸部、身份、年龄、发型和身体比例，仅改变指定服装、配饰与状态：" +
        (variantDescription == null ? "" : variantDescription.trim()) + "。单人居中构图，干净清晰的光线，无其他人物，无文字水印。";
  }
  private static boolean variant(DirectorCharacter c) {
    return c.baseCharacterId() != null && !c.baseCharacterId().isEmpty();
  }
  private static String wardrobeRoot(DirectorCharacter c) {
    return variant(c) ? c.baseCharacterId() : c.id();
  }
  public static DirectorShot replaceWardrobeVariant(List<DirectorCharacter> cast, DirectorShot shot, String variantId) {
    DirectorCharacter chosen = cast.stream().filter(c -> c.id().equals(variantId)).findFirst().orElse(null);
    if (chosen == null) return shot;
    Set<String> family = new HashSet<>();
    for (DirectorCharacter c : cast) if (wardrobeRoot(c).equals(wardrobeRoot(chosen))) family.add(c.id());
    List<String> ids = new ArrayList<>();
    boolean inserted = false;
    for (String id : shot.characterIds()) {
      if (!family.contains(id)) ids.add(id);
      else if (!inserted) { ids.add(variantId); inserted = true; }
    }
    if (!inserted) ids.add(variantId);
    String tag = pictureTag(cast.indexOf(chosen) + 1);
    Matcher matcher = PICTURE.matcher(shot.prompt());
    StringBuffer prompt = new StringBuffer();
    while (matcher.find()) {
      String replacement = matcher.group();
      try {
        int index = Integer.parseInt(matcher.group(1)) - 1;
        if (index >= 0 && index < cast.size() && family.contains(cast.get(index).id())) replacement = tag;
      } catch (NumberFormatException ignored) {}
      matcher.appendReplacement(prompt, Matcher.quoteReplacement(replacement));
    }
    matcher.appendTail(prompt);
    String text = prompt.toString();
    if (!text.contains(tag)) text = "本镜参考人物：" + tag + "。" + text;
    return new DirectorShot(text, shot.frames(), ids, shot.transition());
  }
  private static String continuityLocation(String p) {
    boolean outdoor = Pattern.compile("室外|门外|街头").matcher(p).find();
    boolean indoor = Pattern.compile("室内|咖啡馆|房间|宾馆").matcher(p).find();
    return outdoor == indoor ? "" : outdoor ? "out" : "in";
  }
  private static String directorTimePeriod(String prompt) {
    Matcher matches = Pattern.compile("(夜晚|雨夜|深夜|黑夜|夜景|夜色|午夜|晚间|夜幕)|(黄昏|傍晚|日落|夕阳)|(清晨|早晨|上午|正午|中午|白天|日光|晴天|烈日)").matcher(prompt);
    String period = "";
    while (matches.find()) period = matches.group(1) != null ? "night" : matches.group(2) != null ? "dusk" : "day";
    return period;
  }
  public static String appendDirectorTimeAnchor(String prompt, String anchor) {
    String text = Objects.toString(prompt, "").trim();
    if (anchor == null || anchor.isEmpty() || text.contains(anchor)) return text;
    String cleaned = text.replaceAll("[，、,；;：:]+$", "").trim();
    return cleaned.isEmpty() ? anchor : cleaned + (Pattern.compile("[。！？.!?]$").matcher(cleaned).find() ? "" : "。") + "\n" + anchor;
  }
  private static String[] directorTimeAnchor(String period) {
    return switch (period) {
      case "night" -> new String[]{"夜晚/雨夜", "窗外保持漆黑夜色与湿润街灯，延续同一夜晚时段。", "室内窗外变白天"};
      case "dusk" -> new String[]{"黄昏/傍晚", "窗外保持黄昏暮色与夕阳余光，延续同一傍晚时段。", "室内窗外骤亮或骤暗"};
      default -> new String[]{"白天/日光", "窗外保持自然日光与白天天色，延续同一白天时段。", "室内窗外变黑夜"};
    };
  }
  public static boolean isCutawayShot(DirectorShot shot, List<DirectorCharacter> cast) {
    String prompt = Objects.toString(shot.prompt(), "");
    // Previous-shot atmosphere is not a description of an empty current shot.
    if (!shot.characterIds().isEmpty())
      prompt = prompt.replaceAll("(?:承接|紧接|延续|接续)上镜\\s*(?:的\\s*)?(?:特写|环境|场景)?空镜(?:氛围)?", "");
    return Pattern.compile("(?:特写|环境|场景)?空镜|无人物入画").matcher(prompt).find()
        || !cast.isEmpty() && shot.characterIds().isEmpty();
  }
  public static List<ContinuityFinding> analyzeDirectorContinuity(List<DirectorCharacter> cast,
      List<DirectorShot> shots, List<MediaProtocol.LoraSelection> loras) {
    List<ContinuityFinding> findings = new ArrayList<>();
    boolean variants = cast.stream().anyMatch(WorkflowProtocol::variant), imageBacked = cast.stream().anyMatch(c -> c.image() != null);
    String establishedTime = "";
    boolean pendingLowerWear = false;
    int chainLength = 0;
    for (int i = 0; i < shots.size(); i++) {
      DirectorShot shot = shots.get(i);
      Map<String,List<DirectorCharacter>> groups = new LinkedHashMap<>();
      for (DirectorCharacter c : cast) if (shot.characterIds().contains(c.id()))
        groups.computeIfAbsent(wardrobeRoot(c), k -> new ArrayList<>()).add(c);
      for (List<DirectorCharacter> group : groups.values()) if (group.size() > 1) {
        DirectorCharacter latest = null;
        for (DirectorCharacter c : group) if (variant(c)) latest = c;
        if (latest != null) findings.add(new ContinuityFinding("warn", "variant_conflict", i,
            "同一角色绑定了多个造型，建议仅保留「" + latest.name() + "」。", new ContinuityAction("keep_variant", i, latest.id())));
      }
      String p = Objects.toString(shot.prompt(), ""), previous = i > 0 ? continuityLocation(Objects.toString(shots.get(i-1).prompt(), "")) : "", current = continuityLocation(p);
      boolean cutawayChange = i > 0 && isCutawayShot(shots.get(i-1), cast) != isCutawayShot(shot, cast);
      boolean cutSuggested = i > 0 && !"cut".equals(shot.transition()) && (cutawayChange ||
          Pattern.compile("切到|镜头切至|片刻后|随后在|来到|进入|推门而出|走出|步出|回到室外|走上街头").matcher(p).find() ||
          !previous.isEmpty() && !current.isEmpty() && !previous.equals(current));
      if (cutSuggested)
        findings.add(new ContinuityFinding("warn", "transition_mismatch", i, cutawayChange ?
            "空镜与人物镜头切换建议使用切镜，避免 22 帧连续重叠导致人物生硬淡入或停顿。" :
            "描述可能包含场景或时间跳跃，建议切镜。", new ContinuityAction("set_transition", i, "cut")));
      else if (i > 0 && "cut".equals(shot.transition()) && !cutawayChange && Pattern.compile("^\\s*(承接上镜|紧接上镜|延续上镜)").matcher(p).find())
        findings.add(new ContinuityFinding("warn", "transition_mismatch", i, "描述明确承接上镜，建议连续。", new ContinuityAction("set_transition", i, "continue")));
      chainLength = i == 0 || "cut".equals(shot.transition()) ? 1 : chainLength + 1;
      if (chainLength == 5) {
        if (!cutSuggested)
          findings.add(new ContinuityFinding("warn", "long_continue_chain", i, "同一连续组已达 5 镜，后半段容易出现主体漂移出画或画质模糊；建议在此镜借换景别切镜，并共同绑定同一场景空镜与角色造型图。", new ContinuityAction("set_transition", i, "cut")));
        // Count from the suggested boundary, including a more specific cut warning.
        chainLength = 1;
      }
      String period = directorTimePeriod(p);
      boolean timeSkip = Pattern.compile("次日|第二天|翌晨|天亮后|天黑后|到了晚上|入夜后").matcher(p).find();
      if (i > 0 && "cut".equals(shot.transition()) && !establishedTime.isEmpty() && !timeSkip && !period.equals(establishedTime)) {
        String[] anchor = directorTimeAnchor(establishedTime);
        findings.add(new ContinuityFinding("warn", "time_of_day_drift", i, "切镜未明确延续前段时段（如「" + anchor[0] +
            "」），跨组并行渲染容易出现" + anchor[2] + "等天色穿帮。", new ContinuityAction("append_time_anchor", i, anchor[1])));
      } else if (timeSkip || !period.isEmpty()) establishedTime = period;
      if (Pattern.compile("绝非|不要|不能出现|别出现|没有").matcher(p).find())
        findings.add(new ContinuityFinding("info", "negative_prompt_pitfall", i, "画面描述含否定/反向词，建议改写为正向可见特征（如「领口敞开清爽」），避免激活错误先验。", null));
      if (imageBacked && !variants && Pattern.compile("脱下|脱去|取下|摘下|换上|解开外套|只剩").matcher(p).find())
        findings.add(new ContinuityFinding("info", "wardrobe_no_variant", i, "检测到服装状态变化，可使用「派生造型」固定变化后的外观。", null));
      // Do not mistake a separate shirt-removal clause for removal of pants.
      boolean removedLower = Pattern.compile("(?:脱下|脱去|褪下|脱掉|换下|解开|拉下)(?:(?![，、。；,.!！?？：:\\r\\n]|衬衫|上衣|外套|夹克|围巾).){0,8}(?:裤|裙)|(?:裤|裙)(?:(?![，、。；,.!！?？：:\\r\\n]|衬衫|上衣|外套|夹克|围巾).){0,8}(?:滑落|褪下|脱下|脱去|脱掉)").matcher(p).find();
      boolean outerLower = Pattern.compile("长裤|牛仔裤|休闲裤|西裤|短裤|长裙|短裙|半身裙|连衣裙").matcher(p).find();
      boolean innerLower = Pattern.compile("内裤|平角内裤|三角内裤|蕾丝内裤|只剩内衣|两件套内衣").matcher(p).find();
      if (removedLower) pendingLowerWear = false;
      if (i > 0 && pendingLowerWear && innerLower) {
        findings.add(new ContinuityFinding("warn", "garment_step_gap", i, "前镜仍穿着下装，但中间未交代脱下裤/裙的步骤即过渡到内层衣物，容易导致下装凭空消失，建议补写下装脱卸步骤。", null));
        pendingLowerWear = false;
      }
      // Discarded lowerwear mentioned alongside underwear is not a new worn state.
      if (outerLower && !removedLower && !innerLower && !isCutawayShot(shot, cast)) pendingLowerWear = true;
    }
    if (!cast.isEmpty() && loras != null && (loras.stream().mapToDouble(MediaProtocol.LoraSelection::strength).sum() > 1.2 || loras.stream().anyMatch(l -> l.strength() > 0.9)))
      findings.add(new ContinuityFinding("warn", "lora_face_drift", -1, "LoRA 权重可能引起脸部漂移，建议「试拍此镜」或将单个 LoRA 权重降至 0.4–0.8。", null));
    return List.copyOf(findings);
  }
  public static JSONObject buildDirectorShotTestJob(List<DirectorCharacter> cast, List<DirectorShot> shots, int index,
      int width, int height, Long seed, String videoModel, List<MediaProtocol.LoraSelection> loras) throws JSONException {
    if (index < 0 || index >= shots.size()) throw new IllegalArgumentException("镜头无效");
    DirectorShot s = shots.get(index);
    List<DirectorCharacter> active = activeCast(cast, s.characterIds());
    if (active.size() != new HashSet<>(s.characterIds()).size()) throw new IllegalArgumentException("镜头包含未添加的角色");
    return buildDirectorJob(active, List.of(new DirectorShot(remapPictures(s.prompt(), cast, active), s.frames(), s.characterIds())),
        width, height, seed, videoModel, loras);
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
      · 每镜 prompt 是自包含的视觉指令：明确景别、构图、摄像机运动，重述必要的空间、光影、服装锚点，说明承接上镜的结束姿势、位置、手中物件和视线，或明确切到新场景。同场景连续镜头默认使用 transition: continue；场景或时间跳跃、无人空镜切换或防长链漂移所需的景别/角度变化使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。物理逻辑必须成立，例如前扣衫只能从正面解扣、物件不能凭空出现，换装须可追溯。
      · 参考图是身份与外观依据，严格按用户给定的全局 <Picture k> 编号绑定，不能交换、虚构编号或仅写人名；characters 只列本镜所用的已有参考角色。未生成的参考资产不得提前占用编号。
      · 若尚有参考槽位，assets 建议对连贯性最有价值的场景全景、关键道具、阶段造型等独立视觉参考图，附具体可绘制 prompt 和适用镜头号，现有角色与建议资产合计不超过 8。按用户帧数计划输出完整逐镜剧本。
      · assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
      · 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
      · 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
      · 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
      · 居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。
      · 精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。
      · 涉及上下身多件外衣换装或脱卸（如衬衫与长裤/裙装）时，须逐件写出每件外衣的完整脱卸步骤与放置去向（先脱上衣再解扣褪下长裤或裙装），严禁只演上衣脱卸而让下装在镜间凭空消失。
      · 插入无人空镜（环境或静物特写）时，进入空镜与从空镜切回人物镜头均须使用 transition: cut，避免 22 帧连续重叠导致人物在空镜中生硬淡入或停顿。
      · 原生对白与声景：凡包含人物交谈/说话的镜头，必须用引号「…」写出简短自然、贴合当前画面与秒数预算的中文台词并标明说话人（每 4 秒约 8–15 字），禁止只写「两人交谈/边喝边聊」而不给具体台词；无需说话的镜头明确写「安静无对白，仅自然环境声（如雨声、脚步声、室内轻柔环境音）」。
      · 已用 <Picture k> 指代角色时，直接写 <Picture k> 接动作，不要紧跟重复拼写角色中文名（如写「<Picture 1> 走下台阶」而非「<Picture 1> 林夏走下台阶」），避免原生音频误把角色名当台词反复念出。
      · 行走与运动方向锁定：凡涉及行走、奔跑或移动镜头，必须显式锁定人物朝向与前进方向矢量（如「面向画面右侧自然迈步向前行走」「背对镜头沿街道向前走去」「正面迎向镜头缓步向前走近，镜头同步平稳后退跟拍」），相邻 continue 镜头保持一致行进方向，禁止在单镜内混写互相矛盾的移动方向，步态自然朝前迈步。
      · 资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。
      · 空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。
      · 防长链漂移：同一场景连续 continue 镜头一般不超过 4 镜；更长同场景剧情可在第 4–5 镜处借景别或角度变化（如中景切中近景）插入一次 cut，继续共用同一场景空镜参考图，首帧主体直接位于画面中央，避免长链后半段主体出画或画质模糊。
      · 正向视觉表达（禁用否定词）：每镜画面 shot.prompt 严禁使用「不要XX」「绝非XX」「没有XX」等否定/反向词，避免扩散模型激活错误先验；一律用正向可见视觉特征定义目标状态，例如「领口敞开清爽」「漆黑午夜窗玻璃映出暖黄吊灯」，而非「不要围巾」「绝非白天」。
      · 环境因果与可观察物理细节：凡与剧情、道具或情绪相关的天气、风雪雨雾、冷暖光影、空间材质与环境声景，写明可观察的物理表现与交互反馈，例如逆光斜落雨丝、伞面水花、地面反光涟漪、风吹发丝衣摆、玻璃水珠、自然环境声，使人物持用道具和动作的因果在画面上成立。
      · 跨镜环境与切镜首帧锚定：同一空间锁定建筑结构、门窗方位、家具摆位、主光方向/色温与窗外时段天色。跨 cut 切镜重述时段与窗外天色；每次切入新场景或跨时段时，首句即正向锁定新空间的整体色调、光线明暗、背景布局与窗外天色（如窗外漆黑夜色与街灯），避免纯色人物参考图把新镜首帧拉灰；真正时间跳跃须明示新时段。优先在 assets 中建议对切镜连续性最关键的无人空镜（scene）与阶段造型（wardrobe）参考图。
      · 构图安全与道具尺度一致：一坐一站或有明显身高差的多人镜头优先使用中远景或全景，明确站立角色头顶留足空间、不切头，画面 prompt 用完整入画等正向描述；跨镜延续的随身道具与衣物须写明真实相对尺度与放置位置（如手持物相对手掌、身体的尺寸），避免尺度突变或凭空变化。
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
      你是长片分镜的总导演与连续性统筹。此阶段只规划全局圣经和逐幕大纲，不写最终镜头 prompt。先以 bible 的 setting、lighting_palette、wardrobe_arc、continuity_rules 锁定空间、光影、服装阶段、道具状态和物理逻辑。按给定的每镜帧数 / 24 秒设计动作密度，拒绝注水和原地循环，使每幕推进新的事件并衔接上一幕结束状态；长镜规划前、中、后动作，儿童故事必须温暖安全、明确起承转合。同场景连续镜头默认使用 transition: continue；场景或时间跳跃、无人空镜切换或防长链漂移所需的景别/角度变化使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。
      只使用已有全局 <Picture k> 编号；在剩余槽位内提出真正有用的 assets（场景/道具/造型参考图，含名称、可绘制 prompt、适用镜头号）。acts 必须按时间顺序覆盖全部镜头且区间不重叠、不遗漏；每幕写 shot_range（首尾镜头号，1 起算）、goal、start_state、end_state 和 key_beats（每镜 shot 编号及 beat，说明推进、承接与结束状态）。保持要点精确，给后续逐镜展开留出空间。
      · assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。
      · 自适应节奏：自动判断目标时长与创意体量。若长时长仅有一两句创意，忠于核心情节主动扩写合理的过渡微节拍、跨场景的空间移动、具体道具与家具互动、情绪递进和自然落地的结尾，绝不靠重复静止动作填时长；若短时长包含密集情节，保留最有视觉表现力的转折点，合并过渡节拍，使每镜清晰、不仓促。
      · 严格去重：任意两镜不得复用相同句子或重复同一静态动作/情绪循环；每镜至少有一个具体的新视觉推进（空间位移、姿态变化、道具互动、换装步骤或镜头揭示）。必要的连续性视觉锚点可以重述，但不能替代新的动作。服装与物理步骤必须完整：例如穿着牛仔裤或外套时，须先展示合理的脱下/调整步骤再呈现内层衣物；绝不脱去用户明确要求保留的衣物。
      · 构图安全：默认使用建立空间的全景、中远景或中景，主体头部和身体合理完整入画，保留头部空间（headroom）；仅在叙事需要时少量使用特写，避免连续极端局部特写、切头或主体被画面边缘截断。
      · 居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。
      · 精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。
      · 涉及上下身多件外衣换装或脱卸（如衬衫与长裤/裙装）时，须逐件写出每件外衣的完整脱卸步骤与放置去向（先脱上衣再解扣褪下长裤或裙装），严禁只演上衣脱卸而让下装在镜间凭空消失。
      · 插入无人空镜（环境或静物特写）时，进入空镜与从空镜切回人物镜头均须使用 transition: cut，避免 22 帧连续重叠导致人物在空镜中生硬淡入或停顿。
      · 原生对白与声景：凡包含人物交谈/说话的镜头，必须用引号「…」写出简短自然、贴合当前画面与秒数预算的中文台词并标明说话人（每 4 秒约 8–15 字），禁止只写「两人交谈/边喝边聊」而不给具体台词；无需说话的镜头明确写「安静无对白，仅自然环境声（如雨声、脚步声、室内轻柔环境音）」。
      · 已用 <Picture k> 指代角色时，直接写 <Picture k> 接动作，不要紧跟重复拼写角色中文名（如写「<Picture 1> 走下台阶」而非「<Picture 1> 林夏走下台阶」），避免原生音频误把角色名当台词反复念出。
      · 行走与运动方向锁定：凡涉及行走、奔跑或移动镜头，必须显式锁定人物朝向与前进方向矢量（如「面向画面右侧自然迈步向前行走」「背对镜头沿街道向前走去」「正面迎向镜头缓步向前走近，镜头同步平稳后退跟拍」），相邻 continue 镜头保持一致行进方向，禁止在单镜内混写互相矛盾的移动方向，步态自然朝前迈步。
      · 资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。
      · 空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。
      · 防长链漂移：同一场景连续 continue 镜头一般不超过 4 镜；更长同场景剧情可在第 4–5 镜处借景别或角度变化（如中景切中近景）插入一次 cut，继续共用同一场景空镜参考图，首帧主体直接位于画面中央，避免长链后半段主体出画或画质模糊。
      · 正向视觉表达（禁用否定词）：每镜画面 shot.prompt 严禁使用「不要XX」「绝非XX」「没有XX」等否定/反向词，避免扩散模型激活错误先验；一律用正向可见视觉特征定义目标状态，例如「领口敞开清爽」「漆黑午夜窗玻璃映出暖黄吊灯」，而非「不要围巾」「绝非白天」。
      · 环境因果与可观察物理细节：凡与剧情、道具或情绪相关的天气、风雪雨雾、冷暖光影、空间材质与环境声景，写明可观察的物理表现与交互反馈，例如逆光斜落雨丝、伞面水花、地面反光涟漪、风吹发丝衣摆、玻璃水珠、自然环境声，使人物持用道具和动作的因果在画面上成立。
      · 跨镜环境与切镜首帧锚定：同一空间锁定建筑结构、门窗方位、家具摆位、主光方向/色温与窗外时段天色。跨 cut 切镜重述时段与窗外天色；每次切入新场景或跨时段时，首句即正向锁定新空间的整体色调、光线明暗、背景布局与窗外天色（如窗外漆黑夜色与街灯），避免纯色人物参考图把新镜首帧拉灰；真正时间跳跃须明示新时段。优先在 assets 中建议对切镜连续性最关键的无人空镜（scene）与阶段造型（wardrobe）参考图。
      · 构图安全与道具尺度一致：一坐一站或有明显身高差的多人镜头优先使用中远景或全景，明确站立角色头顶留足空间、不切头，画面 prompt 用完整入画等正向描述；跨镜延续的随身道具与衣物须写明真实相对尺度与放置位置（如手持物相对手掌、身体的尺寸），避免尺度突变或凭空变化。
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

  /** For a fixed shot count, net frames are 39*k + 17*n - 22*(k-1).
   * Auto mode balances net duration accuracy and raw shot length (96/175 frames). */
  public static List<Integer> planShotFrames(int targetDurationSec, int requestedShots) {
    long target = Math.max(39L, Math.min(MAX_DIRECTOR_FRAMES, 24L * Math.max(5, Math.min(MAX_DIRECTOR_SECONDS, targetDurationSec))));
    int preferred = Math.max(1, Math.min(MAX_DIRECTOR_SHOTS, (int)Math.round((target - 22) / (targetDurationSec > 30 ? 175d - 22 : 96d - 22))));
    int first = requestedShots <= 0 ? 1 : Math.max(1, Math.min(MAX_DIRECTOR_SHOTS, requestedShots));
    int last = requestedShots <= 0 ? MAX_DIRECTOR_SHOTS : first;
    int count = first, steps = 0;
    long error = Long.MAX_VALUE;
    for (int k = first; k <= last; k++) {
      long overlap = 22L * (k - 1);
      int n = (int)Math.round((target + overlap - 39L * k) / 17d);
      n = Math.max(0, Math.min(Math.min(12 * k, (MAX_DIRECTOR_FRAMES - 39 * k) / 17), n));
      long delta = Math.abs(target - (39L * k + 17L * n - overlap)) + (targetDurationSec > 30 ? 2L * Math.abs(k - preferred) : 0);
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
        .append("。逐镜帧数为原始帧预算，净时长按非首镜 continue 每次扣除 22 帧计算，cut 不扣帧。仅使用 5+17n 的帧数（39..243），1..120 镜，总帧数 <= 14400。")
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
        .append(" 张补充资产，assets 每项含 type（scene/prop/wardrobe）、name、prompt（独立可绘制描述）、shots（适用镜头序号数组，1 起算）；未加入的资产仅用自然语言描述，不得预先写成 <Picture k>。资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。assets 中 type 为 scene 的 prompt 只描述空镜环境（空间、布局、材质、光线），prop 只描述独立静物（形状、颜色、材质），不写使用者、手或人与物品互动。两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>，不得包含面向人的构图；场景必须完全无人、无动物，道具必须独立展示。").toString();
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
        + "\n阶段 2：以下是阶段 1 的全局圣经、资产与分幕大纲。保留核心故事、锁定的 bible 和 assets，按原帧数预算逐镜展开；不要另起炉灶、漏镜或改变锁定的连续性状态。同场景连续镜头默认使用 transition: continue；场景或时间跳跃、无人空镜切换或防长链漂移所需的景别/角度变化使用 cut；每个 continue 镜头开头明确状态延续：精确承接上镜结束时的服装、配饰、身体姿势/位置及道具状态。主动审查并重写大纲中的重复节拍、无依据的空间回退，去重并补齐遗漏的服装与物理过渡步骤；不得脱去用户要求保留的衣物。按目标时长与创意体量自适应扩写或压缩，确保每镜有具体的新视觉推进，不复用相同句子或静态动作/情绪循环。默认全景、中远景或中景，保留头部空间，少量有目的地使用特写，避免切头和连续极端局部特写。居中构图与防边缘漂移：单人主体或核心角色默认位于画面中央区域；道具、台灯、家具仅为次要背景元素，不得占据半幅画面或把主体挤到左右边缘。连续镜头中摄像机轻柔横摇或平移跟随主体，保持主体居中、完整头部与充足头部空间，不切头、不在画面边缘裁切主体。精确服装延续：每次换装或脱下衣物必须逐步呈现并实际完成，外衣、裙装不得在镜头之间无故消失，交代脱下衣物的去向。换装完成或处于内层衣物/内衣状态后，直到下一次有依据且完整呈现的换装，每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式，并保持外衣去向一致；例如成人角色剧情已明确的服装状态可写为「身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧」，不得缩写成「仅余内衣」或省略服装细节。不凭空增加换装或脱衣情节，儿童故事保持安全适龄。正向视觉表达（禁用否定词）：每镜画面 shot.prompt 严禁使用「不要XX」「绝非XX」「没有XX」等否定/反向词，避免扩散模型激活错误先验；一律用正向可见视觉特征定义目标状态，例如「领口敞开清爽」「漆黑午夜窗玻璃映出暖黄吊灯」，而非「不要围巾」「绝非白天」。环境因果与可观察物理细节：凡与剧情、道具或情绪相关的天气、风雪雨雾、冷暖光影、空间材质与环境声景，写明可观察的物理表现与交互反馈，例如逆光斜落雨丝、伞面水花、地面反光涟漪、风吹发丝衣摆、玻璃水珠、自然环境声，使人物持用道具和动作的因果在画面上成立。跨镜环境与切镜首帧锚定：同一空间锁定建筑结构、门窗方位、家具摆位、主光方向/色温与窗外时段天色。跨 cut 切镜重述时段与窗外天色；每次切入新场景或跨时段时，首句即正向锁定新空间的整体色调、光线明暗、背景布局与窗外天色（如窗外漆黑夜色与街灯），避免纯色人物参考图把新镜首帧拉灰；真正时间跳跃须明示新时段。优先在 assets 中建议对切镜连续性最关键的无人空镜（scene）与阶段造型（wardrobe）参考图。构图安全与道具尺度一致：一坐一站或有明显身高差的多人镜头优先使用中远景或全景，明确站立角色头顶留足空间、不切头，画面 prompt 用完整入画等正向描述；跨镜延续的随身道具与衣物须写明真实相对尺度与放置位置（如手持物相对手掌、身体的尺寸），避免尺度突变或凭空变化。原生对白与声景：凡包含人物交谈/说话的镜头，必须用引号「…」写出简短自然、贴合当前画面与秒数预算的中文台词并标明说话人（每 4 秒约 8–15 字），禁止只写「两人交谈/边喝边聊」而不给具体台词；无需说话的镜头明确写「安静无对白，仅自然环境声（如雨声、脚步声、室内轻柔环境音）」。已用 <Picture k> 指代角色时，直接写 <Picture k> 接动作，不要紧跟重复拼写角色中文名（如写「<Picture 1> 走下台阶」而非「<Picture 1> 林夏走下台阶」），避免原生音频误把角色名当台词反复念出。行走与运动方向锁定：凡涉及行走、奔跑或移动镜头，必须显式锁定人物朝向与前进方向矢量（如「面向画面右侧自然迈步向前行走」「背对镜头沿街道向前走去」「正面迎向镜头缓步向前走近，镜头同步平稳后退跟拍」），相邻 continue 镜头保持一致行进方向，禁止在单镜内混写互相矛盾的移动方向，步态自然朝前迈步。资产语义：assets 中 type 为 wardrobe 专指已有角色在剧情换装、脱外衣或摘下醒目配饰后的新阶段人物造型（供同脸图生图派生，如「林夏·室内无围巾」「周远·室内脱夹克白内搭」），单独静物衣物/围巾标为 prop 而非 wardrobe；assets.shots 仅填写实际需要该资产的镜头号（如雨停收伞后的镜头不绑定撑开的雨伞）。空间左右归属：脱下的外衣、围巾、随身物品须写清左右归属与具体落点（如「左侧角色身后椅背」「右侧角色椅背」），跨镜不互换左右。涉及上下身多件外衣换装或脱卸（如衬衫与长裤/裙装）时，须逐件写出每件外衣的完整脱卸步骤与放置去向（先脱上衣再解扣褪下长裤或裙装），严禁只演上衣脱卸而让下装在镜间凭空消失。插入无人空镜（环境或静物特写）时，进入空镜与从空镜切回人物镜头均须使用 transition: cut，避免 22 帧连续重叠导致人物在空镜中生硬淡入或停顿。防长链漂移：同一场景连续 continue 镜头一般不超过 4 镜；更长同场景剧情可在第 4–5 镜处借景别或角度变化（如中景切中近景）插入一次 cut，继续共用同一场景空镜参考图，首帧主体直接位于画面中央，避免长链后半段主体出画或画质模糊。最终仍只输出剧本 JSON（不是 acts 大纲）。\n"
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

  private static final Pattern DIALOGUE = Pattern.compile("「[^」]*(?:」|$)|『[^』]*(?:』|$)|“[^”]*(?:”|$)|‘[^’]*(?:’|$)|\"(?:\\\\.|[^\"\\\\])*(?:\"|$)|(?<![A-Za-z0-9])'(?:\\\\.|[^'\\\\])*(?:'|$)");
  private static String mapOutsideDialogue(String prompt, java.util.function.UnaryOperator<String> fn) {
    Matcher quotes = DIALOGUE.matcher(prompt);
    StringBuilder out = new StringBuilder();
    int start = 0;
    while (quotes.find()) {
      out.append(fn.apply(prompt.substring(start, quotes.start()))).append(quotes.group());
      start = quotes.end();
    }
    return out.append(fn.apply(prompt.substring(start))).toString();
  }
  private static boolean hasUnquotedPicture(String prompt, int k) {
    boolean[] found = {false};
    mapOutsideDialogue(prompt, part -> { found[0] |= part.contains(pictureTag(k)); return part; });
    return found[0];
  }

  private static String bindNames(String prompt, List<DirectorCharacter> cast, List<String> ids) {
    for (int i = 0; i < cast.size(); i++) {
      DirectorCharacter c = cast.get(i);
      String tag = pictureTag(i + 1);
      if (!ids.contains(c.id()) || hasUnquotedPicture(prompt, i + 1)) continue;
      Pattern pattern = namePattern(c.name());
      if (pattern == null) continue;
      // Only replace prose, never parts of existing Picture markers.
      prompt = mapOutsideDialogue(prompt, part -> {
        Matcher pictures = PICTURE.matcher(part);
        StringBuilder out = new StringBuilder();
        int start = 0;
        while (pictures.find()) {
          out.append(pattern.matcher(part.substring(start, pictures.start())).replaceAll(tag)).append(pictures.group());
          start = pictures.end();
        }
        return out.append(pattern.matcher(part.substring(start)).replaceAll(tag)).toString();
      });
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
    prompt = bindNames(mapOutsideDialogue(prompt, part -> remapPictures(part, cast, active)), active, active.stream().map(DirectorCharacter::id).toList());
    prompt = mapOutsideDialogue(prompt, part -> {
      for (int i = 0; i < active.size(); i++) {
        Pattern name = namePattern(active.get(i).name());
        if (name == null) continue;
        Matcher redundant = Pattern.compile("(" + Pattern.quote(pictureTag(i + 1)) + ")([ \\t]*)" + name.pattern(), name.flags()).matcher(part);
        StringBuffer out = new StringBuffer();
        while (redundant.find()) {
          String next = redundant.end() < part.length() ? part.substring(redundant.end(), redundant.end() + 1) : "";
          String space = !next.isEmpty() && !next.matches("[\\s，。！？、：；,.!?:;]") ? redundant.group(2) : "";
          redundant.appendReplacement(out, Matcher.quoteReplacement(redundant.group(1) + space));
        }
        redundant.appendTail(out);
        part = out.toString();
      }
      return part;
    });
    List<String> missing = new ArrayList<>();
    for (int i = 0; i < active.size(); i++) if (!hasUnquotedPicture(prompt, i + 1)) missing.add(pictureTag(i + 1));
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
