package com.wayne.prismtask;

import static org.junit.Assert.*;
import static com.wayne.prismtask.WorkflowProtocol.*;
import java.io.File;
import java.nio.file.*;
import java.util.*;
import org.json.*;
import org.junit.Test;

public class WorkflowProtocolTest {
  private final DirectorCharacter chase = new DirectorCharacter("chase", "Chase", new File("chase.jpg"), "lib-chase");
  private final DirectorCharacter rainbow = new DirectorCharacter("dash", "Rainbow Dash", new File("dash.jpg"), "lib-dash");
  private final List<DirectorCharacter> characters = List.of(chase, rainbow);

  @Test public void scriptAssetImagePromptsRemovePortraitClausesAndPictureReferences() {
    String scene = "空镜场景摄影，画面中完全无人、无人物、无动物（empty scene, no people, no person, no characters）：";
    String sceneEnd = "。清晰环境实景，无人物入画，无文字水印。";
    String prop = "纯静物道具独立展示，完全无人、无手、无人物（isolated object only, no people, no hands）：";
    String propEnd = "。干净中性背景，无文字水印。";
    assertEquals(scene + "温馨卧室一角，米色墙面，木地板，柔和的暖色灯光" + sceneEnd,
        buildScriptAssetImagePrompt("scene", "温馨卧室一角，米色墙面，木地板，柔和的暖色灯光，背景虚化，适合人物居中构图"));
    assertEquals(prop + "复古深木色扶手椅，坐垫柔软" + propEnd,
        buildScriptAssetImagePrompt("prop", "复古深木色扶手椅，坐垫柔软，作为 <Picture 1> 的主要落座支撑点"));
    assertEquals(scene + "木桌，蓝窗，柔和 暖光" + sceneEnd,
        buildScriptAssetImagePrompt("scene", " ，、木桌 <picture\t2>，人物居中构图；供 <Picture 3> 使用。蓝窗，\n 柔和   暖光，，。 "));
    assertEquals(prop + "铜钥匙" + propEnd, buildScriptAssetImagePrompt("prop", "铜钥匙，供角色使用。"));
    assertEquals("纯服装/造型参考展示，无文字水印：蓝色布衣，适合人物居中构图。",
        buildScriptAssetImagePrompt("wardrobe", "蓝色布衣，<Picture 1>适合人物居中构图。"));
    assertEquals("铜钥匙，无文字水印。", buildScriptAssetImagePrompt("other", "  <Picture 4>铜钥匙。 "));
    assertEquals("无文字水印。", buildScriptAssetImagePrompt(null, null));
    assertFalse(buildScriptAssetImagePrompt("scene", "，背景虚化。").contains("：。"));
  }

  @Test public void everyScriptPromptRequiresStandaloneSceneAndPropAssets() {
    String rule = "两类资产 prompt 严禁出现「人物」「角色」「背景虚化」「适合人物居中」或 <Picture k>";
    for (String prompt : List.of(directorScriptSystemPrompt(), kidsScriptSystemPrompt(), scriptOutlineSystemPrompt(),
        buildDirectorScriptPrompt("寻宝", characters, 10, 2, ""), buildKidsExpansionPrompt("寻宝", characters, 10, 2, ""),
        buildScriptOutlinePrompt("寻宝", characters, 10, 2, "", false),
        buildScriptFromOutlinePrompt("寻宝", characters, 10, 2, "", false, parseScriptOutline("大纲")))) {
      assertTrue(prompt.contains(rule));
      assertTrue(prompt.contains("scene 的 prompt 只描述空镜环境"));
      assertTrue(prompt.contains("prop 只描述独立静物"));
    }
  }

  @Test public void directorAndKidsHonorChosenUpscaleModeForLongVideos() throws Exception {
    WorkflowDrafts drafts = new WorkflowDrafts();
    List<DirectorShot> shots = List.of(new DirectorShot("first", 124, List.of()),
        new DirectorShot("second", 243, List.of()));
    assertTrue(totalFrames(shots) > 73);
    for (WorkflowDrafts.Video settings : List.of(drafts.director, drafts.kids.video)) {
      settings.upscaleEnabled = true;
      for (String mode : List.of("restore", "alternate", "fast")) {
        settings.upscaleMode = mode;
        var submission = WorkflowSection.buildVideoSubmission(List.of(), shots, settings, null);
        JSONObject body = MediaProtocol.mediaJob(submission.job(), submission.upscale(), submission.upscaleMode());
        assertEquals(mode, body.getJSONObject("upscale").getString("mode"));
        assertTrue(body.getJSONObject("upscale").getBoolean("enabled"));
      }
      settings.upscaleEnabled = false;
      var submission = WorkflowSection.buildVideoSubmission(List.of(), shots, settings, null);
      assertFalse(MediaProtocol.mediaJob(submission.job(), submission.upscale(), submission.upscaleMode()).has("upscale"));
    }
  }

  @Test public void ipRosterParsesEmbeddedJsonDeduplicatesAndCaps() throws Exception {
    String raw = "{\"ip\":\"Pony\",\"style\":\"3D\",\"characters\":["
        + "{\"name\":\"Rainbow Dash\",\"role\":\"pilot\",\"appearance\":\"blue {coat}\"},"
        + "{\"name\":\" Ｒａｉｎｂｏｗ dash \",\"appearance\":\"duplicate\"},{\"name\":\"Twilight\",\"appearance\":\"purple\"},{}]}";
    for (String input : List.of(raw, "prose {bad}\n```json\n" + raw + "\n```")) {
      IpRoster roster = parseIpRoster(input);
      assertTrue(roster.structured()); assertEquals("Pony", roster.ip()); assertEquals("3D", roster.style());
      assertEquals(2, roster.characters().size());
      IpCandidate first = roster.characters().get(0);
      assertEquals("Rainbow Dash", first.name); assertEquals("pilot", first.role); assertEquals("blue {coat}", first.appearance);
      assertTrue(first.selected); assertNotEquals(first.id, roster.characters().get(1).id);
    }
    IpRoster fallback = parseIpRoster("1. 阿奇：蓝色制服\n2、毛毛: 红色帽子\n3. 阿奇: 重复");
    assertFalse(fallback.structured()); assertEquals(2, fallback.characters().size());
    assertEquals("毛毛", fallback.characters().get(1).name);
    assertEquals("红色帽子", fallback.characters().get(1).appearance);
    JSONArray many = new JSONArray();
    for (int i = 0; i < 20; i++) many.put(new JSONObject().put("name", "Hero " + i));
    assertEquals(12, parseIpRoster(new JSONObject().put("characters", many).toString()).characters().size());
    assertTrue(parseIpRoster("").characters().isEmpty());
  }

  @Test public void ipDiscoveryAndSheetPromptsSpecifyIdentityLayoutAndCount() {
    String roster = ipRosterPrompt("汪汪队", "3D 动画", 6);
    for (String term : List.of("汪汪队", "3D 动画", "6 位", "\"characters\"", "\"role\"", "\"appearance\"", "JSON"))
      assertTrue(term, roster.contains(term));
    assertTrue(ipRosterPrompt("IP", "", 0).contains("4–8"));
    for (String style : List.of("single", "turnaround", "expressions")) {
      String prompt = buildIpCharacterPrompt("Pony", "Rainbow", "blue", style, false);
      assertTrue(prompt.contains("Rainbow")); assertTrue(prompt.contains("无文字")); assertFalse(prompt.contains("唯一身份依据"));
      switch (style) {
        case "single" -> assertTrue(prompt.contains("单角色全身"));
        case "turnaround" -> { assertTrue(prompt.contains("侧面")); assertTrue(prompt.contains("背面")); }
        case "expressions" -> { assertTrue(prompt.contains("2×3")); assertTrue(prompt.contains("大笑")); }
      }
      String ref = buildIpCharacterPrompt("Pony", "Rainbow", "blue", style, true);
      assertTrue(ref.startsWith(prompt)); assertTrue(ref.contains("唯一身份依据")); assertTrue(ref.contains("面部特征"));
    }
  }

  @Test public void snapsAndPlansClosestValidTotals() {
    assertEquals(39, snapH3Frames(Integer.MIN_VALUE));
    assertEquals(243, snapH3Frames(Integer.MAX_VALUE));
    assertEquals(39, snapH3Frames(47));
    assertEquals(56, snapH3Frames(48));
    assertEquals(124, snapH3Frames(120));
    for (int sec : new int[]{5, 10, 15, 20}) {
      for (int count = 0; count <= 6; count++) {
        List<Integer> plan = planShotFrames(sec, count);
        assertTrue(plan.size() >= 1 && plan.size() <= 120);
        if (count > 0) assertEquals(count, plan.size());
        assertTrue(MediaProtocol.validDirectorFrames(plan.stream().mapToInt(Integer::intValue).toArray()));
        int total = plan.stream().mapToInt(Integer::intValue).sum();
        int best = Integer.MAX_VALUE;
        for (int k = count == 0 ? 1 : count; k <= (count == 0 ? 120 : count); k++)
          for (int n = 0; n <= 12*k && 39*k+17*n <= 14400; n++) best = Math.min(best, Math.abs(sec*24-39*k-17*n));
        assertEquals(best, Math.abs(sec*24-total));
      }
    }
  }

  @Test public void tenMinuteDirectorUsesLongShotsAndFullBudget() throws Exception {
    List<Integer> auto = planShotFrames(600,0);
    int total=auto.stream().mapToInt(Integer::intValue).sum();
    assertTrue(auto.size()>=59 && auto.size()<=70);
    assertTrue(total>=14380 && total<=14400);
    assertTrue(auto.stream().allMatch(MediaProtocol::validH3Frames));
    List<Integer> full=planShotFrames(600,120);
    assertEquals(120,full.size());
    assertTrue(MediaProtocol.validDirectorFrames(full.stream().mapToInt(Integer::intValue).toArray()));
    List<DirectorShot> scenes=full.stream().map(f->new DirectorShot("scene",f,List.of())).toList();
    assertEquals(120,buildDirectorJob(List.of(),scenes,832,480,null).getJSONArray("shots").length());
    assertEquals(14400,planShotFrames(600,75).stream().mapToInt(Integer::intValue).sum());
    assertFalse(MediaProtocol.validDirectorFrames(java.util.stream.IntStream.generate(()->39).limit(121).toArray()));
  }

  @Test public void promptBuildersIncludeVisualGuidanceAndBudget() {
    String forbidden = "L" + "20";
    String director = buildDirectorScriptPrompt("Island " + forbidden, characters, 20, 4, "animation");
    String kids = buildKidsExpansionPrompt("汪汪队和小马宝莉一起探险", characters, 10, "明快");
    for (String prompt : List.of(director, kids)) {
      for (String value : List.of("Chase", "Rainbow Dash", "<Picture 1>", "<Picture 2>", "5+17n", "14400", "\"shots\"", "\"characters\""))
        assertTrue(value, prompt.contains(value));
      assertFalse(prompt.contains(forbidden));
    }
    String ip = buildIpCharacterPrompt("Pony", "Rainbow Dash", "blue and rainbow");
    assertTrue(ip.contains("Pony") && ip.contains("Rainbow Dash") && ip.contains("blue and rainbow"));
    assertFalse(ip.contains(forbidden));
    assertTrue(director.contains("\"prompt\":\"中景：<Picture 1> 和 <Picture 2>"));
  }

  @Test public void directorBindsNamesAndRemapsGlobalTagsInActiveOrder() throws Exception {
    List<DirectorCharacter> cast = List.of(new DirectorCharacter("l", "landiy", new File("l.jpg"), null),
        new DirectorCharacter("m", "manping", new File("m.jpg"), null),
        new DirectorCharacter("a", "Al", new File("a.jpg"), null), new DirectorCharacter("c", "小鹿", new File("c.jpg"), null));
    assertEquals("<Picture 1> and <Picture 2> wave", bindDirectorPrompt("LANDIY and manping wave", cast, List.of("l", "m")));
    assertEquals("<Picture 1> greets landiy", bindDirectorPrompt("<Picture 2> greets <Picture 1>", cast, List.of("m")));
    assertEquals("<Picture 2> greets <Picture 1>", bindDirectorPrompt("<Picture 1> greets <Picture 2>", cast, List.of("m", "l")));
    assertEquals("<Picture 1> walks with <Picture 1>; walk, Aladdin, _Al", bindDirectorPrompt("Al walks with al; walk, Aladdin, _Al", cast, List.of("a")));
    assertEquals("<Picture 1>在森林里", bindDirectorPrompt("小鹿在森林里", cast, List.of("c")));
    assertEquals("<Picture 1> and <Picture 2>", bindDirectorPrompt("<Picture 1> and <Picture 2>", cast, List.of("l", "m")));
    assertEquals("本镜参考人物：<Picture 1>、<Picture 2>。A forest", bindDirectorPrompt("A forest", cast, List.of("missing", "m", "l")));
    assertEquals("landiy sees <Picture 2>", bindDirectorPrompt("landiy sees <Picture 2>", cast, List.of()));
    DirectorShot parsed = parseGeneratedScript("manping walks", cast, 5).shots().get(0);
    assertEquals("<Picture 2> walks", parsed.prompt());
    assertEquals(List.of("m"), parsed.characterIds());
    JSONObject scene = buildDirectorJob(cast, List.of(parsed), 832, 480, null).getJSONArray("shots").getJSONObject(0);
    assertEquals("<Picture 1> walks", scene.getString("prompt"));
    assertEquals("m", scene.getJSONArray("images").getString(0));
    assertEquals("<Picture 2> walks", parsed.prompt());
    assertTrue(bindingHint(new DirectorShot("Scene", 73, List.of("m")), cast).contains("manping → <Picture 2>"));
    assertEquals("", bindingHint(parsed, cast));
  }

  @Test public void characterPromptUsesVisualDescriptionForCodexOnlyWhenAvailable() {
    for (String engine : List.of("codex", "media")) {
      String prompt = buildIpCharacterPrompt("汪汪队", "阿奇（Chase）", "蓝色制服", "turnaround", true, engine);
      assertTrue(prompt.contains("蓝色制服") && prompt.contains("三视图") && prompt.contains("唯一身份依据"));
      assertEquals("media".equals(engine), prompt.contains("汪汪队"));
      assertEquals("media".equals(engine), prompt.contains("阿奇（Chase）"));
    }
    assertTrue(buildIpCharacterPrompt("汪汪队", "阿奇", "  ", "single", false, "codex").contains("汪汪队」中的角色「阿奇"));
  }

  @Test public void parsesRawAndFencedScriptsAndResolvesReferences() {
    String raw = "{\"title\":\"Island\",\"shots\":[{\"prompt\":\"Chase finds a {map}\",\"frames\":123,"
        + "\"characters\":[\"chase\",\"Rainbow Dash\",\"unknown\"]},{\"prompt\":\"Fly\",\"frames\":2,\"characters\":[\"<Picture 2>\"]}]}";
    for (String input : List.of(raw, "Here is the result:\n```json\n" + raw + "\n```\nEnd.")) {
      ParsedScript result = parseGeneratedScript(input, characters, 10);
      assertTrue(result.structured());
      assertEquals("Island", result.title());
      assertEquals(2, result.shots().size());
      assertEquals(List.of("chase","dash"), result.shots().get(0).characterIds());
      assertEquals("<Picture 1> finds a {map}", result.shots().get(0).prompt());
      assertEquals(List.of("dash"), result.shots().get(1).characterIds());
      assertEquals(124, result.shots().get(0).frames());
      assertEquals(39, result.shots().get(1).frames());
    }
  }

  @Test public void capsExcessiveFramesAndShotCount() throws Exception {
    JSONArray shots = new JSONArray();
    for (int i = 0; i < 125; i++) shots.put(new JSONObject().put("prompt", "scene " + i).put("frames", 250));
    ParsedScript result = parseGeneratedScript(new JSONObject().put("shots", shots).toString(), characters, 20);
    assertTrue(result.structured());
    assertEquals(120, result.shots().size());
    assertTrue(MediaProtocol.validDirectorFrames(result.shots().stream().mapToInt(DirectorShot::frames).toArray()));
    assertTrue(totalFrames(result.shots()) > 14383);
  }

  @Test public void plainTextFallbackAndEmptyResult() {
    ParsedScript result = parseGeneratedScript("1. Chase walks.\n2. Rainbow Dash flies.\n3. They meet.", characters, 10);
    assertFalse(result.structured());
    assertEquals(3, result.shots().size());
    assertEquals(List.of("chase"), result.shots().get(0).characterIds());
    assertEquals(List.of("dash"), result.shots().get(1).characterIds());
    assertTrue(MediaProtocol.validDirectorFrames(result.shots().stream().mapToInt(DirectorShot::frames).toArray()));
    assertEquals(2, parseGeneratedScript("A forest.\n\nA beach.", characters, 5).shots().size());
    assertTrue(parseGeneratedScript("", characters, 5).shots().isEmpty());
  }

  @Test public void buildsTextAndReferenceDirectorJobs() throws Exception {
    JSONObject text = buildDirectorJob(List.of(), List.of(new DirectorShot("A forest",124,List.of())), 832,480, null);
    assertEquals("director", text.getString("capability"));
    assertEquals("h3md", text.getString("profile"));
    assertFalse(text.has("characters"));
    assertFalse(text.has("seed"));
    for (int n = 1; n <= 8; n++) {
      List<DirectorCharacter> refs = new ArrayList<>();
      for (int i = 0; i < n; i++) refs.add(new DirectorCharacter("id"+i, "Name"+i, new File(i+".jpg"), null));
      List<String> ids = refs.stream().map(DirectorCharacter::id).toList();
      JSONObject job = buildDirectorJob(refs,List.of(new DirectorShot("Scene",90,ids)),480,832,7L);
      assertEquals("h3md_ref", job.getString("profile"));
      assertEquals(n, job.getJSONArray("characters").length());
      assertEquals("ref"+(n-1),job.getJSONArray("characters").getJSONObject(n-1).getString("slot"));
      assertEquals(ids.get(n-1),job.getJSONArray("shots").getJSONObject(0).getJSONArray("images").getString(n-1));
      assertEquals(7, job.getLong("seed"));
    }
  }

  @Test public void rejectsInvalidDirectorRequests() {
    List<DirectorShot> valid = List.of(new DirectorShot("scene",124,List.of("chase")));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(characters,valid,321,480,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(characters,valid,1536,1536,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(List.of(),valid,832,480,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(characters,List.of(new DirectorShot("scene",40,List.of())),832,480,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(characters,Collections.nCopies(60,new DirectorShot("scene",243,List.of())),832,480,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(characters,List.of(),832,480,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(Collections.nCopies(9,chase),valid,832,480,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(List.of(chase,chase),valid,832,480,null));
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(List.of(new DirectorCharacter("chase","Chase",null,null)),valid,832,480,null));
  }

  @Test public void directorJobActivatesContinuityAndErosLoras() throws Exception {
    List<DirectorShot> shots = List.of(
        new DirectorShot("First", 73, List.of(), "continue"),
        new DirectorShot("Second", 73, List.of(), "cut"),
        new DirectorShot("Third", 73, List.of()),
        new DirectorShot("Fourth", 73, List.of(), "invalid"));
    for (List<DirectorCharacter> cast : List.of(List.<DirectorCharacter>of(), characters)) {
      var loras = List.of(new MediaProtocol.LoraSelection("motion.safetensors", 0.6));
      JSONObject job = buildDirectorJob(cast, shots, 832, 480, null, "h3_eros", loras);
      assertEquals(cast.isEmpty() ? "h3md_eros" : "h3md_ref_eros", job.getString("profile"));
      assertEquals(loras, MediaProtocol.parseLoraSelections(job.getJSONArray("loras")));
      JSONArray wire = job.getJSONArray("shots");
      assertFalse(wire.getJSONObject(0).has("transition"));
      assertEquals("cut", wire.getJSONObject(1).getString("transition"));
      assertEquals("continue", wire.getJSONObject(2).getString("transition"));
      assertEquals("continue", wire.getJSONObject(3).getString("transition"));
      assertEquals(292, totalFrames(shots));
      assertEquals(248, netDirectorFrames(shots));
      assertFalse(buildDirectorJob(cast, shots, 832, 480, null).has("loras"));
      assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(cast, shots, 832, 480, null, "h3", List.of(new MediaProtocol.LoraSelection("x", 3))));
    }
  }

  @Test public void workflowSourcesContainNoBackendName() throws Exception {
    String forbidden = "L" + "20";
    Path root = Paths.get("src/main/java/com/wayne/prismtask");
    if (!Files.exists(root)) root = Paths.get("app").resolve(root);
    for (String name : List.of("WorkflowProtocol.java","WorkflowDrafts.java","WorkflowSection.java"))
      assertFalse(name, new String(Files.readAllBytes(root.resolve(name)), java.nio.charset.StandardCharsets.UTF_8).contains(forbidden));
  }

  @Test public void workflowHistoryKeepsTransportSeparateFromEngineTag() throws Exception {
    for (String kind : List.of("codex","media","llm")) {
      PrismApp.Job job = new PrismApp.Job();
      job.id = "test"; job.base = "https://example.org"; job.url = "/v1/jobs/test";
      job.mode = "text"; job.prompt = "story"; job.model = "model"; job.status = "completed";
      job.created = 1; job.engine = "workflow"; job.kind = kind; job.task = "剧本生成";
      job.credentialSlot = kind.equals("llm") ? "media" : kind;
      PrismApp.Job restored = PrismApp.Job.parse(job.json(), new File("."));
      assertEquals("workflow", restored.engine);
      assertEquals(kind, restored.kind);
      assertEquals(job.task, restored.task);
      assertEquals(job.credentialSlot, restored.credentialSlot);
      assertEquals("codex".equals(kind), restored.usesCodex());
      assertEquals("llm".equals(kind), restored.usesLlm());
      JSONObject legacy = job.json(); legacy.remove("engine"); legacy.remove("kind"); legacy.remove("task");
      PrismApp.Job old = PrismApp.Job.parse(legacy, new File("."));
      assertTrue(old.usesCodex());
      assertEquals("", old.task);
    }
  }

  @Test public void removingCastMemberDoesNotRetargetPictureMarkers() {
    assertEquals("Chase and <Picture 1> wave.", remapPictures("<Picture 1> and <Picture 2> wave.",
        characters, List.of(rainbow)));
  }

  @Test public void workflowSystemsMatchDesktopAndExposeTaskSpecificDefaults() throws Exception {
    Map<String,String> systems = Map.of("DIRECTOR_SCRIPT_SYSTEM", directorScriptSystemPrompt(),
        "KIDS_SCRIPT_SYSTEM", kidsScriptSystemPrompt(), "IP_ROSTER_SYSTEM", ipRosterSystemPrompt(),
        "SCRIPT_OUTLINE_SYSTEM", scriptOutlineSystemPrompt());
    assertEquals(directorScriptSystemPrompt(), defaultWorkflowSystemPrompt("director"));
    assertEquals(kidsScriptSystemPrompt(), defaultWorkflowSystemPrompt("kids"));
    assertEquals(ipRosterSystemPrompt(), defaultWorkflowSystemPrompt("ip"));
    assertEquals(scriptOutlineSystemPrompt(), defaultWorkflowSystemPrompt("outline"));
    assertTrue(directorScriptSystemPrompt().contains("物理逻辑"));
    assertTrue(kidsScriptSystemPrompt().contains("危险模仿"));
    assertTrue(ipRosterSystemPrompt().contains("不虚构"));
    assertTrue(scriptOutlineSystemPrompt().contains("key_beats"));
    for (String system : List.of(directorScriptSystemPrompt(), kidsScriptSystemPrompt(), scriptOutlineSystemPrompt())) {
      for (String term : List.of("自适应节奏", "长时长仅有一两句创意", "过渡微节拍", "空间移动", "家具互动", "情绪递进", "自然落地的结尾",
          "短时长包含密集情节", "合并过渡节拍", "任意两镜不得复用相同句子", "新视觉推进", "牛仔裤或外套", "脱下/调整步骤",
          "绝不脱去用户明确要求保留的衣物", "全景、中远景或中景", "headroom", "连续极端局部特写", "切头"))
        assertTrue(term, system.contains(term));
    }
    Path desktop = Paths.get("desktop-web/static/app.js");
    if (!Files.exists(desktop)) desktop = Paths.get("../desktop-web/static/app.js");
    if (Files.isRegularFile(desktop)) {
      String js = Files.readString(desktop).replace("\r\n", "\n");
      for (var entry : systems.entrySet()) {
        String marker = "const " + entry.getKey() + " = `";
        int start = js.indexOf(marker);
        assertTrue(entry.getKey(), start >= 0);
        start += marker.length();
        assertEquals(entry.getKey(), js.substring(start, js.indexOf("`;", start)), entry.getValue());
      }
      String prompt = buildScriptFromOutlinePrompt("寻宝", characters, 60, 8, "", false, parseScriptOutline("大纲"));
      String stage2 = prompt.lines().filter(line -> line.startsWith("阶段 2：")).findFirst().orElseThrow();
      int stage2Start = js.indexOf("'\\n阶段 2：");
      assertTrue("Stage-2 directive present", stage2Start >= 0);
      int stage2End = js.indexOf("\\n'+", stage2Start);
      assertTrue("Stage-2 directive terminates", stage2End > stage2Start);
      assertEquals("Stage-2 directive parity", stage2, js.substring(stage2Start + 3, stage2End));
    }
  }

  @Test public void directorOutlineAndExpansionRequireCenteredFramingAndExactWardrobe() {
    String stage2 = buildScriptFromOutlinePrompt("成年角色换装后继续剧情", characters, 60, 8, "", false,
        parseScriptOutline("大纲"));
    List<String> rules = List.of("单人主体或核心角色默认位于画面中央区域",
        "道具、台灯、家具仅为次要背景元素", "不得占据半幅画面或把主体挤到左右边缘",
        "连续镜头中摄像机轻柔横摇或平移跟随主体", "保持主体居中、完整头部与充足头部空间",
        "不切头、不在画面边缘裁切主体", "每次换装或脱下衣物必须逐步呈现并实际完成",
        "外衣、裙装不得在镜头之间无故消失", "每一后续镜头必须逐件明确重述准确的颜色、面料/材质和衣物款式",
        "身穿黑色蕾丝胸罩与配套黑色蕾丝内裤，外衣与裙装已脱下置于身侧",
        "不得缩写成「仅余内衣」或省略服装细节", "不凭空增加换装或脱衣情节，儿童故事保持安全适龄");
    for (String prompt : List.of(directorScriptSystemPrompt(), scriptOutlineSystemPrompt(), stage2))
      for (String rule : rules) assertTrue(rule, prompt.contains(rule));
    assertFalse(kidsScriptSystemPrompt().contains("黑色蕾丝胸罩"));
  }

  @Test public void longScriptThresholdsAndTokenFloor() {
    assertFalse(shouldUseTwoStage(59, 7)); assertTrue(shouldUseTwoStage(60, 1));
    assertFalse(shouldUseTwoStage(5, 7)); assertTrue(shouldUseTwoStage(5, 8));
    assertTrue(shouldUseTwoStage(60, 0)); assertTrue(shouldUseTwoStage(30, 16));
    assertEquals(0, minimumScriptMaxTokens(59, 7)); assertEquals(8192, minimumScriptMaxTokens(60, 1));
    assertEquals(8192, minimumScriptMaxTokens(5, 8)); assertEquals(8192, minimumScriptMaxTokens(149, 15));
    assertEquals(16384, minimumScriptMaxTokens(150, 1)); assertEquals(16384, minimumScriptMaxTokens(5, 16));
    WorkflowDrafts.TextEngine engine = new WorkflowDrafts.TextEngine();
    assertTrue(engine.twoStage); assertEquals("", engine.systemPrompt);
    assertEquals(directorScriptSystemPrompt(), engine.effectiveSystem("director"));
    engine.systemPrompt = "  自定义规则 "; engine.twoStage = false;
    engine.raiseScriptTokens(150, 1); engine.raiseScriptTokens(5, 1);
    assertEquals(16384, engine.maxTokens); assertEquals("自定义规则", engine.effectiveSystem("kids"));
    WorkflowDrafts.TextEngine copy = engine.copy();
    assertFalse(copy.twoStage); assertEquals(engine.systemPrompt, copy.systemPrompt);
    engine.systemPrompt = "changed"; assertEquals("自定义规则", copy.effectiveSystem("ip"));
  }

  @Test public void promptBuildersUseAppearanceContinuityAndPerShotTimeBudgets() {
    Map<String,String> desc = Map.of("chase", "蓝色制服", "dash", "彩色鬃毛");
    String director = buildDirectorScriptPrompt("寻宝", characters, 60, 8, "手绘", desc);
    String kids = buildKidsExpansionPrompt("寻宝", characters, 60, 8, "手绘", desc);
    String outline = buildScriptOutlinePrompt("寻宝", characters, 60, 8, "手绘", true, desc);
    for (String prompt : List.of(director, kids, outline)) {
      for (String term : List.of("<Picture 1> Chase；外观：蓝色制服", "<Picture 2> Rainbow Dash；外观：彩色鬃毛",
          "镜 8：", "秒", "8 个镜头", "至多 6 张", "寻宝", "手绘"))
        assertTrue(term, prompt.contains(term));
      assertFalse(prompt.contains("简洁"));
      assertTrue(prompt.contains("槽位的 <Picture k> 为唯一规范身份"));
      assertTrue(prompt.contains("不混用两个名字"));
    }
    assertTrue(director.contains("0–2 秒") && director.contains("2–5 秒") && director.contains("下一镜"));
    assertTrue(director.contains("\"transition\":\"continue\""));
    assertTrue(outline.contains("shot_range") && outline.contains("key_beats"));
    assertFalse(ipRosterPrompt("Pony", "", 6).contains("简洁"));
    assertEquals("<Picture 3> Rainbow Dash", scriptReferenceName(3, "Rainbow Dash"));
  }

  @Test public void richOutlineAndScriptMetadataCarryForwardWithLegacyFallback() throws Exception {
    String outlineJson = """
        {"title":"规划","bible":{"setting":"左窗右门","lighting_palette":"暖光","wardrobe_arc":["蓝衣","绿衣"],"continuity_rules":["道具在右手"]},
        "assets":[{"name":"房间","type":"scene","prompt":"木窗、蓝门","shots":[1,2,2,-1,"3"]},{"name":"无效"}],
        "acts":[{"shot_range":[1,2],"start_state":"关门","end_state":"开门","key_beats":[{"shot":1,"beat":"寻找钥匙"}]}]}
        """;
    ScriptOutline outline = parseScriptOutline("前言 {bad}\n```json\n"+outlineJson+"\n```");
    assertTrue(outline.structured());
    assertEquals("左窗右门", new JSONObject(outline.bibleText()).getString("setting"));
    assertEquals(List.of(new ScriptAsset("房间", "scene", "木窗、蓝门", List.of(1,2))), outline.assets());
    String expand = buildScriptFromOutlinePrompt("寻宝", characters, 60, 8, "手绘", false, outline);
    assertTrue(expand.contains("阶段 2") && expand.contains("寻找钥匙") && expand.contains("左窗右门"));
    assertTrue(expand.contains("保留核心故事、锁定的 bible 和 assets"));
    assertTrue(expand.contains("主动审查并重写大纲中的重复节拍、无依据的空间回退，去重并补齐遗漏的服装与物理过渡步骤"));
    assertFalse(expand.contains("保留其 bible、assets 和所有关键节拍"));
    ParsedScript result = parseGeneratedScript("""
        {"title":"分镜","notes":["不要跨轴","保持暖光"],"shots":[{"prompt":"Chase开门","frames":158,"transition":"continue"},
        {"prompt":"<Picture 2>转身","frames":73,"transition":"cut"},{"prompt":"门","transition":"invalid"}]}
        """, characters, 10, outline);
    assertTrue(result.structured());
    assertEquals(outline.bibleText(), result.bibleText()); assertEquals(outline.assets(), result.assets());
    assertEquals("不要跨轴\n保持暖光", result.notes());
    assertEquals("<Picture 1>开门", result.shots().get(0).prompt());
    assertEquals(List.of("continue","cut",""), result.shots().stream().map(DirectorShot::transition).toList());
    ParsedScript explicit = parseGeneratedScript("{\"bible\":{\"setting\":\"新房间\"},\"assets\":[],\"shots\":[{\"prompt\":\"门\"}]}", characters, 5, outline);
    assertEquals("新房间", new JSONObject(explicit.bibleText()).getString("setting")); assertTrue(explicit.assets().isEmpty());
    ScriptOutline raw = parseScriptOutline("部分大纲 {格式出错");
    assertFalse(raw.structured());
    assertTrue(buildScriptFromOutlinePrompt("寻宝", characters, 60, 8, "", false, raw).contains(raw.raw()));
    ParsedScript fallback = parseGeneratedScript("镜头1：门\n镜头2：窗", List.of(), 5, outline);
    assertFalse(fallback.structured()); assertEquals(2, fallback.shots().size()); assertEquals(outline.assets(), fallback.assets());
    ParsedScript legacy = parseGeneratedScript("{\"title\":\"旧作\",\"notes\":\"旧备注\",\"shots\":[{\"prompt\":\"旧镜头\",\"frames\":39}]}", List.of(), 5);
    assertEquals(new DirectorShot("旧镜头", 39, List.of()), legacy.shots().get(0));
    assertEquals("旧备注", legacy.notes()); assertEquals("", legacy.bibleText()); assertTrue(legacy.assets().isEmpty());
    assertEquals("", new ParsedScript("legacy", List.of(), false).notes());
  }

  @Test public void frameCappingPreservesTransitionOnDirectorWire() throws Exception {
    JSONArray items = new JSONArray();
    for (int i = 0; i < 120; i++) items.put(new JSONObject().put("prompt", "scene").put("frames", 243).put("transition", "cut"));
    ParsedScript script = parseGeneratedScript(new JSONObject().put("shots", items).toString(), List.of(), 600);
    assertTrue(script.shots().stream().allMatch(shot -> "cut".equals(shot.transition())));
    assertTrue(totalFrames(script.shots()) <= MAX_DIRECTOR_FRAMES);
    JSONObject wire = buildDirectorJob(List.of(), script.shots(), 832, 480, null);
    for (int i = 0; i < items.length(); i++) {
      assertEquals("cut", wire.getJSONArray("shots").getJSONObject(i).getString("transition"));
    }
  }

  private static List<DirectorShot> shots(String... prompts) {
    return Arrays.stream(prompts).map(p -> new DirectorShot(p, 73, List.of())).toList();
  }

  @Test public void duplicateDetectorCatchesRepeatingCyclesAndNormalizedNearMatches() throws Exception {
    String a = "中景：<Picture 1> 推开书房的木窗，阳光照亮桌上的青色花瓶，镜头缓慢推近。";
    String b = "近景：<Picture 2> 将铜钥匙递给同伴，两人沿走廊走到蓝色大门前。";
    String c = "特写：<Picture 1> 双手摊开地图，指向河流与山峰之间的蜿蜒小路。";
    String distinct = "远景：火车驶过荒原，白云从山顶掠过，飞鸟向南方远去。";
    assertEquals(List.of(new DuplicateShotPair(1,4), new DuplicateShotPair(2,5), new DuplicateShotPair(3,6)),
        findDuplicateShots(shots(a,b,c,a,b,c)));
    assertEquals(List.of(new DuplicateShotPair(1,2)), findDuplicateShots(shots(a,
        a.replace("中景","全景").replace("<Picture 1>","<picture 3>").replaceAll("[，。]", " "))));
    assertEquals(List.of(new DuplicateShotPair(1,2)), findDuplicateShots(shots(a,a.replace("青色","蓝色"))));
    assertTrue(findDuplicateShots(shots(a,b,c,distinct,"近景：开门","特写：开门","")).isEmpty());
    assertTrue(findDuplicateShots(List.of()).isEmpty());
    assertEquals("", duplicateShotMessage(shots(a,b)));
    assertTrue(duplicateShotMessage(shots(a,a)).contains("镜 1 / 2"));
    assertEquals(8, findDuplicateShots(Collections.nCopies(120, new DirectorShot(a,73,List.of()))).size());
    // Optional private feedback regression input: never include real history in public source.
    String fixturePath = System.getenv("PRISM_DUPLICATE_SHOT_FIXTURE");
    if (fixturePath != null && !fixturePath.isBlank()) {
      JSONArray fixture = new JSONObject(Files.readString(Paths.get(fixturePath))).getJSONArray("shots");
      List<DirectorShot> actual = new ArrayList<>();
      for (int i = 0; i < fixture.length(); i++) actual.add(new DirectorShot(fixture.getJSONObject(i).getString("prompt"),73,List.of()));
      assertEquals(List.of(new DuplicateShotPair(20,28), new DuplicateShotPair(20,31), new DuplicateShotPair(21,27),
          new DuplicateShotPair(21,30), new DuplicateShotPair(27,30), new DuplicateShotPair(28,31), new DuplicateShotPair(29,32)),
          findDuplicateShots(actual));
    }
  }

  @Test public void premiseCastNameChipsSkipBlankNamesAndInsertAtSelectionOrEnd() {
    assertTrue(castNames(List.of()).isEmpty());
    assertTrue(castNames(List.of(new DirectorCharacter("empty","  ",null,null))).isEmpty());
    assertEquals(List.of("Chase", "小猫"), castNames(List.of(chase,
        new DirectorCharacter("blank","",null,null), new DirectorCharacter("cat"," 小猫 ",null,null))));
    assertEquals(new CastNameInsertion(1,1,"小猫"), castNameInsertion("前后","小猫",true,1,1));
    assertEquals(new CastNameInsertion(1,3,"小狗"), castNameInsertion("前小猫后","小狗",true,1,3));
    assertEquals(new CastNameInsertion(2,2," 小猫"), castNameInsertion("前后","小猫",false,1,1));
    assertEquals(new CastNameInsertion(3,3,"小猫"), castNameInsertion("前后 ","小猫",false,0,0));
    assertEquals(new CastNameInsertion(0,0,"小猫"), castNameInsertion("","小猫",false,-1,-1));
  }
}
