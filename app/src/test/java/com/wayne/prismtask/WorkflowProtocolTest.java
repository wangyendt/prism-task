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
}
