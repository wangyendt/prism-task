package com.wayne.prismtask;

import static org.junit.Assert.*;
import static com.wayne.prismtask.WorkflowProtocol.*;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import org.json.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class WorkflowHistoryTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  private PrismApp.Job job(String kind, String label) throws Exception {
    PrismApp.Job j = new PrismApp.Job();
    j.id = "history-job"; j.url = "https://example.test/jobs/history-job"; j.base = "https://example.test";
    j.engine = "workflow"; j.kind = kind; j.task = label; j.mode = "text"; j.prompt = "original";
    j.model = "known"; j.status = "completed";
    j.result.put("text", "{\"title\":\"Velvet Tides\",\"shots\":[{\"prompt\":\"<Picture 1> meets <Picture 2>\",\"frames\":124,\"characters\":[\"Landiy\",\"Manping\"]}]}");
    return j;
  }
  private File image(File dir, String name) throws Exception {
    File file = new File(dir, name); Files.write(file.toPath(), new byte[]{1, 2, 3}); return file;
  }
  private JSONObject ref(File f) throws Exception {
    return new JSONObject().put("filename", f.getName()).put("mime", "image/png");
  }
  private Protocol.Catalog catalog() {
    return new Protocol.Catalog("test", "", false, List.of(new Protocol.Model("known", "Known", List.of("high"), "high", List.of("text"))), new JSONObject());
  }

  private boolean restore(WorkflowDrafts drafts, PrismApp.Job job, File history) throws Exception {
    return WorkflowHistory.restore(drafts, job,
        WorkflowHistory.stageReferences(job, history, temp.newFolder()), catalog());
  }

  private void assertDetached(File source, File restored) throws Exception {
    assertNotNull(restored); assertNotEquals(source, restored);
    assertNotEquals(source.getParentFile(), restored.getParentFile());
    assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(restored.toPath()));
  }

  @Test public void stagedMediaSlotsSurviveSourceDeletionBeforeApplyingDraft() throws Exception {
    File history = temp.newFolder("artifacts"), cache = new File(temp.newFolder(), "draft-refs");
    File photo = image(history, "reference-image.png"), audio = image(history, "reference-voice.wav");
    File missing = new File(history, "reference-gone.png");
    PrismApp.Job j = job("media", "???");
    j.references.addAll(List.of(photo, audio, missing));
    j.retrySpec = new JSONObject().put("fileSlots", new JSONObject().put("image", ref(photo))
        .put("audio", ref(audio).put("mime", "audio/wav")).put("ref0", ref(missing)));
    WorkflowHistory.StagedReferences staged = WorkflowHistory.stageReferences(j, history, cache);
    Files.delete(photo.toPath()); Files.delete(audio.toPath());
    Map<String, MediaPayload.Slot> slots = staged.slots(j.retrySpec, List.of("image", "audio", "ref0"));
    assertEquals(Set.of("image", "audio"), slots.keySet());
    assertDetached(photo, slots.get("image").file()); assertDetached(audio, slots.get("audio").file());
    assertEquals(cache, slots.get("image").file().getParentFile());
    assertEquals("audio/wav", slots.get("audio").mime());
  }

  @Test public void restoreIpDiscoveryDraftAndRosterForBothTextEngines() throws Exception {
    File dir = temp.newFolder();
    for (String engine : List.of("codex", "llm")) {
      WorkflowDrafts.Kids k = new WorkflowDrafts().kids;
      k.ipName = "小马宝莉"; k.ipNotes = "3D 动画"; k.ipCount = 8; k.sheetStyle = "turnaround";
      k.discoverText.engine = engine; k.discoverText.codex.model = "known"; k.discoverText.codex.effort = "high";
      k.discoverText.profile = "local"; k.discoverText.maxTokens = 4096; k.discoverText.thinking = true;
      k.imageCodex.model = "image-model"; k.imageSize = "1536x1024";
      PrismApp.Job j = job(engine, "IP 角色发现");
      j.retrySpec = new JSONObject().put("workflowDraft", WorkflowHistory.discovery(k).draft());
      j.result.put("text", "```json\n{\"ip\":\"小马宝莉\",\"characters\":[{\"name\":\"云宝\",\"role\":\"主角\",\"appearance\":\"蓝色\"}]}\n```");
      j = PrismApp.Job.parse(j.json(), dir);
      WorkflowDrafts d = new WorkflowDrafts();
      assertTrue(restore(d, j, dir));
      assertEquals("kids", d.tab); assertEquals("library", d.kids.tab);
      assertEquals("小马宝莉", d.kids.ipName); assertEquals("3D 动画", d.kids.ipNotes);
      assertEquals(8, d.kids.ipCount); assertEquals("turnaround", d.kids.sheetStyle);
      assertEquals(engine, d.kids.discoverText.engine); assertEquals(4096, d.kids.discoverText.maxTokens);
      assertTrue(d.kids.discoverText.thinking);
      assertEquals(engine.equals("llm") ? "local" : "known", engine.equals("llm") ? d.kids.discoverText.profile : d.kids.discoverText.codex.model);
      assertEquals("image-model", d.kids.imageCodex.model);
      assertEquals("1536x1024", d.kids.imageSize);
      assertEquals(1, d.kids.roster.size()); assertEquals("云宝", d.kids.roster.get(0).name);
      assertTrue(d.kids.roster.get(0).selected); assertFalse(d.kids.batchActive);
      j.status = "failed"; assertTrue(restore(d, j, dir));
      assertTrue(d.kids.roster.isEmpty());
    }
  }

  @Test public void scriptDraftRestoresCustomAndLibraryImagesAndResultAfterReload() throws Exception {
    File dir = temp.newFolder();
    File custom = image(dir, "reference-custom.png"), lib = image(dir, "library.png");
    WorkflowDrafts original = new WorkflowDrafts();
    WorkflowDrafts.Script s = original.script;
    s.target = "kids"; s.premise = "A story"; s.style = "soft"; s.seconds = 15; s.shotCount = 3;
    s.text.codex.model = "known"; s.text.codex.manual = true; s.text.codex.effort = "high";
    s.text.maxTokens = 4096; s.text.thinking = true;
    s.characters.add(new DirectorCharacter("hero", "Landiy", lib, "lib"));
    s.characters.add(new DirectorCharacter("friend", "Manping", custom, null, "hero"));
    s.descriptions.put("friend", "description");
    WorkflowHistory.Snapshot snapshot = WorkflowHistory.script(s);
    assertEquals(Set.of("cast1"), snapshot.files().keySet());
    assertEquals(custom, snapshot.files().get("cast1").file());
    PrismApp.Job j = job("codex", "剧本生成");
    j.draftReferences.add(custom);
    j.retrySpec = new JSONObject().put("type", "codex").put("references", new JSONArray())
        .put("workflowDraft", snapshot.draft()).put("draftReferences", new JSONObject().put("cast1", ref(custom)));
    j = PrismApp.Job.parse(j.json(), dir);
    assertEquals(List.of(custom), j.draftReferences); assertTrue(j.references.isEmpty());
    WorkflowDrafts restored = new WorkflowDrafts();
    restored.libraryCharacters = List.of(new DirectorCharacter("lib", "Landiy", lib, "lib"));
    assertTrue(restore(restored, j, dir));
    assertEquals("script", restored.tab); s = restored.script;
    assertEquals("kids", s.target); assertEquals("A story", s.premise); assertEquals("soft", s.style);
    assertEquals(15, s.seconds); assertEquals(3, s.shotCount); assertFalse(s.text.codex.manual);
    assertEquals("high", s.text.codex.effort); assertEquals(4096, s.text.maxTokens); assertTrue(s.text.thinking);
    assertEquals(lib, s.characters.get(0).image());
    File restoredImage = s.characters.get(1).image();
    assertDetached(custom, restoredImage);
    assertEquals("hero", s.characters.get(1).baseCharacterId());
    assertEquals("description", s.descriptions.get("friend")); assertEquals("Velvet Tides", s.parsed.title());
    assertEquals(List.of("hero", "friend"), s.parsed.shots().get(0).characterIds());
    assertEquals(j.result.optString("text"), s.raw); assertEquals(s.characters, s.generatedCharacters);
    // Missing optional photo must not prevent exact text replay.
    Files.delete(custom.toPath()); j.status = "failed";
    assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(restoredImage.toPath()));
    assertTrue(PrismApp.canRetry(j, dir));
    assertTrue(restore(restored, j, dir));
    assertNull(restored.script.characters.get(1).image()); assertNull(restored.script.parsed);
  }

  @Test public void legacyScriptAndKidsExpansionPreserveTextModelAndParsedShots() throws Exception {
    File dir = temp.newFolder(), lib = image(dir, "library.png");
    WorkflowDrafts d = new WorkflowDrafts();
    d.libraryCharacters = List.of(new DirectorCharacter("lib", "Landiy", lib, "lib"));
    for (String premise : List.of("Velvet Tides", "Landiy & Manping")) {
      PrismApp.Job j = job("llm", "剧本生成");
      j.prompt = "编写连贯的导演分镜剧本。\n故事创意：" + premise + "\n风格：\n参考角色（按素材顺序）：\n<Picture 1> landiy\n<Picture 2> Manping\n仅输出一个 JSON 对象：{}\n目标 20 秒，24fps；使用 4 个镜头";
      JSONObject spec = new JSONObject().put("prompt", j.prompt).put("profile", "local").put("max_tokens", 4096).put("enable_thinking", true);
      j.retrySpec = new JSONObject().put("body", new JSONObject().put("job", spec));
      assertTrue(restore(d, j, dir));
      assertEquals("script", d.tab); assertEquals(premise, d.script.premise); assertEquals("", d.script.style);
      assertEquals(20, d.script.seconds); assertEquals(4, d.script.shotCount);
      assertEquals(lib, d.script.characters.get(0).image());
      assertEquals("llm", d.script.text.engine); assertEquals("local", d.script.text.profile);
      assertEquals(4096, d.script.text.maxTokens); assertTrue(d.script.text.thinking);
      assertEquals(2, d.script.parsed.shots().get(0).characterIds().size());
      j.task = "故事扩展";
      assertTrue(restore(d, j, dir));
      assertEquals("kids", d.tab); assertEquals("story", d.kids.tab); assertEquals(premise, d.kids.premise);
      assertTrue(d.kids.expandStory); assertEquals(2, d.kids.selectedIds.size()); assertFalse(d.kids.shots.isEmpty());
    }
    assertTrue(buildDirectorScriptPrompt("idea", List.of(), 10, 0, "").contains("不要在 prompt 中写入 <Picture k> 标记，characters 填空数组 []"));
  }

  @Test public void kidsAndDirectorVideoRestoreSlotsLibraryFallbackAndSettings() throws Exception {
    File dir = temp.newFolder();
    File photo0 = image(dir, "reference-one.png"), photo1 = image(dir, "reference-two.png"), lib = image(dir, "library.png");
    List<DirectorCharacter> chars = List.of(new DirectorCharacter("hero", "Landiy", photo0, "lib"),
        new DirectorCharacter("friend", "Manping", photo1, "removed-library"));
    List<DirectorShot> shots = List.of(new DirectorShot("story", 73, List.of("friend"), "cut"),
        new DirectorShot("next scene", 73, List.of(), "continue"),
        new DirectorShot("legacy", 73, List.of()));
    WorkflowDrafts original = new WorkflowDrafts();
    original.kids.premise = "A story"; original.kids.seconds = 5; original.kids.expandStory = false;
    original.kids.text.engine = "llm"; original.kids.text.profile = "local";
    List<File> detached = new ArrayList<>();
    for (boolean kids : List.of(false, true)) {
      WorkflowDrafts.Video v = kids ? original.kids.video : original.director;
      v.width = 480; v.height = 832; v.seed = "123"; v.upscaleEnabled = true; v.upscaleMode = "alternate";
      v.videoModel = "h3_eros"; v.loras.add(new MediaProtocol.LoraSelection("motion.safetensors", 0.6));
      WorkflowHistory.Snapshot snap = WorkflowHistory.director(original, chars, v);
      assertEquals("h3_eros", snap.draft().getString("videoModel"));
      assertEquals(v.loras, MediaProtocol.parseLoraSelections(snap.draft().getJSONArray("loras")));
      assertTrue(snap.files().isEmpty());
      PrismApp.Job j = job("media", kids ? "小朋友故事视频" : "导演视频");
      j.references.addAll(List.of(photo0, photo1));
      JSONObject spec = buildDirectorJob(chars, shots, v.width, v.height, 123L, v.videoModel, v.loras);
      spec.getJSONArray("shots").getJSONObject(0).getJSONArray("images").put("missing");
      j.retrySpec = new JSONObject().put("workflowDraft", snap.draft()).put("body", new JSONObject().put("job", spec))
          .put("fileSlots", new JSONObject().put("ref0", ref(photo0)).put("ref1", ref(photo1)));
      WorkflowDrafts d = new WorkflowDrafts();
      d.libraryCharacters = List.of(new DirectorCharacter("lib", "Landiy", lib, "lib"));
      assertTrue(restore(d, j, dir));
      assertEquals(kids ? "kids" : "director", d.tab);
      List<DirectorCharacter> restored = kids ? d.kids.temporary : d.director.characters;
      List<DirectorShot> restoredShots = kids ? d.kids.shots : d.director.shots;
      assertEquals(lib, restored.get(0).image()); assertDetached(photo1, restored.get(1).image());
      detached.add(restored.get(1).image());
      assertEquals(List.of("friend"), restoredShots.get(0).characterIds());
      assertEquals("本镜参考人物：<Picture 2>。story", restoredShots.get(0).prompt());
      assertEquals(List.of("cut", "continue", "continue"), restoredShots.stream().map(DirectorShot::transition).toList());
      assertEquals("本镜参考人物：<Picture 1>。story", buildDirectorJob(restored, restoredShots, 480, 832, 123L)
          .getJSONArray("shots").getJSONObject(0).getString("prompt"));
      JSONArray wire = buildDirectorJob(restored, restoredShots, 480, 832, 123L).getJSONArray("shots");
      assertEquals("cut", wire.getJSONObject(0).getString("transition"));
      assertEquals("continue", wire.getJSONObject(1).getString("transition"));
      assertEquals("continue", wire.getJSONObject(2).getString("transition"));
      WorkflowDrafts.Video r = kids ? d.kids.video : d.director;
      assertEquals(480, r.width); assertEquals(832, r.height); assertEquals("123", r.seed);
      assertTrue(r.upscaleEnabled); assertEquals("alternate", r.upscaleMode);
      assertEquals(v.videoModel, r.videoModel); assertEquals(v.loras, r.loras);
      if (kids) {
        assertEquals("story", d.kids.tab); assertEquals("A story", d.kids.premise);
        assertEquals(5, d.kids.seconds); assertFalse(d.kids.expandStory); assertEquals("local", d.kids.text.profile);
      }
      // Legacy director uses the saved actual request slots, even without draft metadata.
      j.retrySpec.remove("workflowDraft"); assertTrue(restore(d, j, dir));
      assertEquals(v.videoModel, r.videoModel); assertEquals(v.loras, r.loras);
      assertEquals(List.of("cut", "continue", "continue"), restoredShots.stream().map(DirectorShot::transition).toList());
      File legacyImage = (kids ? d.kids.temporary : d.director.characters).get(0).image();
      assertDetached(photo0, legacyImage);
      detached.add(legacyImage);
    }
    Files.delete(photo0.toPath()); Files.delete(photo1.toPath());
    for (File copy : detached) assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(copy.toPath()));
  }

  @Test public void restoreKidsExpansionAndCharacterDraftForBothEngines() throws Exception {
    File dir = temp.newFolder(), photo = image(dir, "reference-story.png");
    WorkflowDrafts original = new WorkflowDrafts(), restored = new WorkflowDrafts();
    WorkflowDrafts.Kids k = original.kids;
    k.premise = "story"; k.seconds = 5; k.video.width = 480; k.video.height = 832;
    k.video.upscaleEnabled = true; k.video.upscaleMode = "fast"; k.text.engine = "llm"; k.text.profile = "local";
    WorkflowHistory.Snapshot snap = WorkflowHistory.kids(k, List.of(new DirectorCharacter("hero", "Landiy", photo, null)));
    PrismApp.Job j = job("llm", "故事扩展");
    j.draftReferences.add(photo);
    j.retrySpec = new JSONObject().put("workflowDraft", snap.draft()).put("draftReferences", new JSONObject().put("cast0", ref(photo)));
    assertTrue(restore(restored, j, dir));
    assertEquals("story", restored.kids.tab);
    File restoredPhoto = restored.kids.temporary.get(0).image();
    assertDetached(photo, restoredPhoto);
    Files.delete(photo.toPath()); assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(restoredPhoto.toPath()));
    assertEquals(List.of("hero"), restored.kids.shots.get(0).characterIds()); assertEquals("fast", restored.kids.video.upscaleMode);
    k.appearance = "blue"; k.imageCodex.model = "known"; k.imageCodex.effort = "high";
    k.imageSize = "1536x1024"; k.imageQuality = "high"; k.imageProfile = "flux";
    k.imageWidth = 768; k.imageHeight = 896; k.upscaleEnabled = true; k.upscaleMode = "alternate";
    for (String engine : List.of("codex", "media")) {
      k.imageEngine = engine; j = job(engine, "IP 角色生成");
      j.retrySpec = new JSONObject().put("workflowDraft", WorkflowHistory.character(k, "IP", "Hero").draft());
      assertTrue(restore(restored, j, dir));
      WorkflowDrafts.Kids r = restored.kids;
      assertEquals("kids", restored.tab); assertEquals("library", r.tab); assertEquals("IP", r.group);
      assertEquals("Hero", r.characterName); assertEquals("blue", r.appearance); assertEquals(engine, r.imageEngine);
      assertFalse(r.imageCodex.manual); assertEquals("high", r.imageCodex.effort); assertEquals("1536x1024", r.imageSize);
      assertEquals("flux", r.imageProfile); assertEquals(768, r.imageWidth); assertEquals(896, r.imageHeight);
      assertTrue(r.upscaleEnabled); assertEquals("alternate", r.upscaleMode);
      assertEquals(k.sheetStyle, r.sheetStyle);
    }
  }

  @Test public void groundedStageHistoryRestoresOverrideAttachmentsAndOutlineMetadata() throws Exception {
    File dir = temp.newFolder(), photo = image(dir, "reference-grounded.jpg");
    WorkflowDrafts original = new WorkflowDrafts();
    WorkflowDrafts.Script s = original.script;
    s.premise = "寻宝"; s.seconds = 60; s.shotCount = 8;
    s.text.systemPrompt = " 自定义分镜规则 "; s.text.twoStage = false; s.text.codex.model = "known";
    s.characters.add(new DirectorCharacter("cat", "猫", photo, null));
    s.characters.add(new DirectorCharacter("missing", "无图角色", null, null));
    s.descriptions.put("cat", "橙色毛发");
    String name = scriptReferenceName(1, "猫");
    WorkflowHistory.Snapshot initial = WorkflowHistory.script(s);
    assertEquals(Set.of("cast0"), initial.files().keySet());
    WorkflowHistory.Snapshot grounded = WorkflowHistory.grounded(initial, List.of(new PrismApp.InputImage(photo, name, "image/jpeg", 3)));
    assertTrue(grounded.files().isEmpty());
    assertEquals(name, grounded.draft().getJSONArray("cast").getJSONObject(0).getString("slot"));
    assertFalse(grounded.draft().getJSONArray("cast").getJSONObject(1).has("slot"));
    assertFalse(grounded.draft().getJSONArray("cast").getJSONObject(0).has("draftSlot"));
    ScriptOutline outline = parseScriptOutline("{\"bible\":{\"setting\":\"木屋\"},\"assets\":[{\"name\":\"木屋\",\"type\":\"scene\",\"prompt\":\"暖光木屋\"}],\"acts\":[{\"goal\":\"寻宝\"}]}");
    WorkflowHistory.Snapshot finalDraft = WorkflowHistory.withOutline(grounded, outline);
    PrismApp.Job j = job("codex", "剧本生成");
    j.references.add(photo);
    j.retrySpec = new JSONObject().put("type", "codex").put("mode", "text").put("model", "known")
        .put("instructions", "自定义分镜规则").put("references", new JSONArray().put(ref(photo).put("name", name)))
        .put("workflowDraft", finalDraft.draft());
    j.result.put("text", "{\"title\":\"分镜\",\"shots\":[{\"prompt\":\"<Picture 1>开门\",\"frames\":73,\"transition\":\"continue\"}],\"notes\":\"保持暖光\"}");
    WorkflowDrafts restored = new WorkflowDrafts();
    assertTrue(restore(restored, j, dir));
    assertEquals(" 自定义分镜规则 ", restored.script.text.systemPrompt);
    assertFalse(restored.script.text.twoStage); assertTrue(restored.script.text.showSystem);
    assertDetached(photo, restored.script.characters.get(0).image());
    assertNull(restored.script.characters.get(1).image());
    assertEquals("橙色毛发", restored.script.generatedDescriptions.get("cat"));
    assertEquals(outline.bibleText(), restored.script.parsed.bibleText()); assertEquals(outline.assets(), restored.script.parsed.assets());
    assertEquals("保持暖光", restored.script.parsed.notes()); assertEquals("continue", restored.script.parsed.shots().get(0).transition());
    j.status = "failed"; assertTrue(PrismApp.canRetry(j, dir));

    j.status = "completed"; j.task = "剧本规划";
    j.retrySpec.put("workflowDraft", grounded.draft()); j.result.put("text", outline.raw());
    assertTrue(restore(restored, j, dir)); assertEquals("script", restored.tab); assertNull(restored.script.parsed);
    WorkflowDrafts.Kids k = original.kids;
    k.premise = "story"; k.seconds = 60; k.shotCount = 8; k.text.systemPrompt = "儿童规则"; k.text.twoStage = true;
    j.retrySpec.put("workflowDraft", WorkflowHistory.kids(k, List.of()).draft());
    assertTrue(restore(restored, j, dir)); assertEquals("kids", restored.tab); assertTrue(restored.kids.shots.isEmpty());
    assertNull(restored.kids.parsed); assertEquals("儿童规则", restored.kids.text.systemPrompt);
    assertTrue(restored.kids.text.twoStage);
  }

  @Test public void stage2EligibilityRequiresCompletedWorkflowOutlineWithText() throws Exception {
    PrismApp.Job j = job("codex", "剧本规划");
    assertTrue(WorkflowHistory.canContinueStage2(j));
    for (String status : List.of("running", "queued", "failed", "cancelled", "needs_input")) {
      j.status = status; assertFalse(WorkflowHistory.canContinueStage2(j));
    }
    j.status = "completed";
    for (String label : List.of("剧本生成", "小朋友扩展剧情", "故事扩展")) {
      j.task = label; assertFalse(WorkflowHistory.canContinueStage2(j));
    }
    j.task = "剧本规划"; j.engine = "codex"; assertFalse(WorkflowHistory.canContinueStage2(j));
    j.engine = "workflow";
    for (Object text : List.of("", "  \n ", 42, JSONObject.NULL)) {
      j.result.put("text", text); assertFalse(WorkflowHistory.canContinueStage2(j));
    }
    j.result.remove("text"); assertFalse(WorkflowHistory.canContinueStage2(j));
  }

  @Test public void restoredOutlineStartsDirectExpansionForBothComposersWithDetachedDraftReferences() throws Exception {
    String raw = """
        {"bible":{"setting":"窗户朝东"},"assets":[{"name":"钥匙","type":"prop","prompt":"铜钥匙","shots":[1]}],
         "acts":[{"goal":"寻宝"}]}
        """;
    ScriptOutline expected = parseScriptOutline(raw);
    for (boolean kids : List.of(false, true)) {
      File dir = temp.newFolder(), photo = image(dir, "reference-stage1.png");
      WorkflowDrafts original = new WorkflowDrafts();
      DirectorCharacter cat = new DirectorCharacter("cat", "猫", photo, null);
      WorkflowDrafts.TextEngine text = kids ? original.kids.text : original.script.text;
      text.engine = "llm"; text.profile = "122b-rprmax"; text.twoStage = false; text.systemPrompt = "定制规则";
      WorkflowHistory.Snapshot snapshot;
      if (kids) {
        var k = original.kids; k.premise = "寻宝"; k.seconds = 10; k.shotCount = 2;
        k.descriptions.put("cat", "橙毛");
        snapshot = WorkflowHistory.kids(k, List.of(cat));
      } else {
        var sc = original.script; sc.premise = "寻宝"; sc.style = "暖光"; sc.seconds = 10; sc.shotCount = 2;
        sc.characters.add(cat); sc.descriptions.put("cat", "橙毛");
        snapshot = WorkflowHistory.script(sc);
      }
      PrismApp.Job j = job("llm", "剧本规划");
      j.result.put("text", raw);
      j.draftReferences.add(photo);
      j.retrySpec = new JSONObject().put("workflowDraft", snapshot.draft())
          .put("draftReferences", new JSONObject().put("cast0", ref(photo)));
      WorkflowDrafts d = new WorkflowDrafts();
      assertTrue(restore(d, j, dir));
      assertEquals(kids ? "kids" : "script", d.tab);
      WorkflowDrafts.ScriptInput input = kids ? d.storyInput(d.kids) : d.scriptInput(d.script);
      WorkflowDrafts.LastOutline saved = kids ? d.kids.lastOutline : d.script.lastOutline;
      assertEquals("寻宝", input.premise()); assertEquals(10, input.seconds()); assertEquals(2, input.count());
      assertEquals(kids ? "温暖的儿童动画" : "暖光", input.style());
      assertEquals("橙毛", input.descriptions().get("cat"));
      assertDetached(photo, input.characters().get(0).image());
      assertNull(kids ? d.kids.parsed : d.script.parsed);
      assertEquals(expected.raw(), saved.matching(input).raw());
      WorkflowDrafts.TextEngine restoredText = kids ? d.kids.text : d.script.text;
      assertEquals("122b-rprmax", restoredText.profile); assertFalse(restoredText.twoStage);
      WorkflowHistory.Snapshot draft = kids ? WorkflowHistory.kids(d.kids, input.characters()) : WorkflowHistory.script(d.script);
      String label = kids ? "小朋友扩展剧情" : "剧本生成";
      for (boolean twoStage : List.of(false, true)) {
        restoredText.twoStage = twoStage;
        WorkflowSection.ScriptStage stage = WorkflowSection.firstScriptStage(label, input, restoredText, draft, saved.matching(input));
        assertFalse(stage.planning()); assertEquals(label, stage.label());
        assertEquals("阶段 2 / 2 · " + label, stage.progress());
        assertEquals("定制规则", stage.system());
        assertTrue(stage.prompt().contains("阶段 2")); assertTrue(stage.prompt().contains("窗户朝东"));
        assertTrue(stage.prompt().contains("铜钥匙")); assertTrue(stage.prompt().contains("寻宝"));
        assertEquals(expected.raw(), stage.draft().draft().getJSONObject("outline").getString("raw"));
        assertEquals(draft.files(), stage.draft().files());
        ParsedScript result = parseGeneratedScript("{\"shots\":[{\"prompt\":\"<Picture 1>打开门\"}]}", input.characters(), input.seconds(), stage.outline());
        assertEquals(expected.bibleText(), result.bibleText()); assertEquals(expected.assets(), result.assets());
      }
    }
  }

  @Test public void planSignatureSurvivesModelSwitchButRejectsCoreChangesInEitherComposer() throws Exception {
    ScriptOutline outline = parseScriptOutline("大纲");
    DirectorCharacter cat = new DirectorCharacter("cat", "猫", null, null);
    for (boolean kids : List.of(false, true)) {
      WorkflowDrafts d = new WorkflowDrafts();
      d.script.premise = d.kids.premise = "寻宝"; d.script.seconds = d.kids.seconds = 60;
      d.script.shotCount = d.kids.shotCount = 8;
      d.script.characters.add(cat); d.kids.temporary.add(cat); d.kids.selectedIds.add(cat.id());
      java.util.function.Supplier<WorkflowDrafts.ScriptInput> current = kids ? () -> d.storyInput(d.kids) : () -> d.scriptInput(d.script);
      WorkflowDrafts.TextEngine text = kids ? d.kids.text : d.script.text;
      text.engine = "llm"; text.profile = "122b-rprmax";
      WorkflowDrafts.ScriptInput input = current.get();
      WorkflowHistory.Snapshot draft = kids ? WorkflowHistory.kids(d.kids, input.characters()) : WorkflowHistory.script(d.script);
      String label = kids ? "小朋友扩展剧情" : "剧本生成";
      assertTrue(WorkflowSection.firstScriptStage(label, input, text, draft, null).planning());
      // Stage 1 succeeded; Stage 2 failed, so its retained plan remains available.
      WorkflowDrafts.LastOutline saved = new WorkflowDrafts.LastOutline(outline, input);
      if (kids) d.kids.lastOutline = saved; else d.script.lastOutline = saved;
      text.profile = "122b-abliterix"; text.thinking = true;
      assertSame(outline, WorkflowDrafts.matchingOutline(saved, current.get()));
      text.engine = "codex"; text.codex.model = "known";
      assertSame(outline, WorkflowDrafts.matchingOutline(saved, current.get()));
      assertFalse(WorkflowSection.firstScriptStage(label, current.get(), text, draft, saved.matching(current.get())).planning());
      if (kids) {
        d.kids.premise = ""; assertNull(saved.matching(current.get())); d.kids.premise = "寻宝";
        d.kids.seconds = 180; assertNull(saved.matching(current.get())); d.kids.seconds = 60;
        d.kids.shotCount = 20; assertNull(saved.matching(current.get())); d.kids.shotCount = 8;
        d.kids.selectedIds.clear(); assertNull(saved.matching(current.get()));
      } else {
        d.script.premise = ""; assertNull(saved.matching(current.get())); d.script.premise = "寻宝";
        d.script.seconds = 180; assertNull(saved.matching(current.get())); d.script.seconds = 60;
        d.script.shotCount = 20; assertNull(saved.matching(current.get())); d.script.shotCount = 8;
        d.script.style = "冷光"; assertNull(saved.matching(current.get())); d.script.style = "";
        d.script.target = "kids"; assertNull(saved.matching(current.get())); d.script.target = "director";
        d.script.characters.clear(); assertNull(saved.matching(current.get()));
      }
    }
  }

  @Test public void oldTextSnapshotResetsNewFieldsAndLlmSystemSurvivesHistory() throws Exception {
    WorkflowDrafts d = new WorkflowDrafts();
    d.script.text.systemPrompt = "previous"; d.script.text.twoStage = false;
    PrismApp.Job j = job("llm", "剧本生成");
    JSONObject spec = new JSONObject().put("profile", "local").put("system_prompt", "本地专业规则");
    j.retrySpec = new JSONObject().put("body", new JSONObject().put("job", spec))
        .put("workflowDraft", new JSONObject().put("tab", "script").put("text", new JSONObject().put("engine", "llm")));
    assertTrue(restore(d, j, temp.newFolder()));
    assertTrue(d.script.text.twoStage); assertEquals("本地专业规则", d.script.text.systemPrompt);
    spec.remove("system_prompt");
    assertTrue(restore(d, j, temp.newFolder())); assertEquals("", d.script.text.systemPrompt); assertTrue(d.script.text.twoStage);
  }
}
