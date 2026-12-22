package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;
import org.junit.Test;

public class MediaProtocolTest {
  @Test public void progressAllowlistRejectsInvalidTypesAndScrubsSecrets() throws Exception {
    JSONObject raw = new JSONObject()
        .put("percent", 48.1).put("phase", "upscaling").put("label", "2× SPAN 超清")
        .put("current", 640).put("total", 1331).put("unit", "frames")
        .put("secondsDone", 26.7).put("secondsTotal", 55.5).put("step", 5).put("steps", 8)
        .put("gpus", new JSONArray().put(1).put(2).put(2).put("3").put(false).put(-1).put(1.5))
        .put("queuePosition", 2).put("authorization", "fixture-private").put("unknown", new JSONObject());
    JSONObject safe = MediaProtocol.sanitizeProgress(raw);
    assertNotNull(safe);
    assertEquals(12, safe.length());
    assertEquals(48.1, safe.getDouble("percent"), 0.001);
    assertEquals("2× SPAN 超清", safe.getString("label"));
    assertEquals("[1,2]", safe.getJSONArray("gpus").toString());
    assertFalse(safe.has("authorization"));
    assertFalse(safe.has("unknown"));
    JSONObject invalid = new JSONObject().put("percent", 101).put("current", true)
        .put("total", "4").put("secondsDone", -1).put("unit", new JSONArray())
        .put("label", "<script>").put("phase", "https://fixture.example").put("gpus", new JSONArray().put("1"));
    assertNull(MediaProtocol.sanitizeProgress(invalid));
    assertNull(MediaProtocol.sanitizeProgress(null));
    assertNull(MediaProtocol.sanitizeProgress(new JSONObject()));
    assertNull(MediaProtocol.sanitizeProgress(new JSONObject("{\"percent\":\"NaN\",\"total\":\"Infinity\"}")));
    JSONObject redacted = MediaProtocol.sanitizeProgress(new JSONObject().put("label", "准备 fixture-private"), "fixture-private");
    assertEquals("准备 ••••", redacted.getString("label"));
    assertEquals("准备", MediaProtocol.sanitizeProgress(new JSONObject().put("label", "准备 Bearer private")).getString("label"));
  }

  @Test public void h3LoraMetadataAndLegacyGroupInference() throws Exception {
    JSONObject raw = new JSONObject().put("tasks", new JSONObject()).put("routes", new JSONObject())
        .put("h3_loras", new JSONArray()
            .put(new JSONObject().put("name", "h3/ref2va/MysticXXX_MMH3-V5-ref2va.safetensors")
                .put("label", "MysticXXX MMH3 V5 ref2va").put("default_strength", 0.7)
                .put("group", "ref2va").put("group_label", "多图 / 导演推荐 (REF2VA)")
                .put("recommended_for", new JSONArray().put("ref2va").put("director").put(JSONObject.NULL))
                .put("note", "多图参考/导演模式适配"))
            .put(new JSONObject().put("name", "legacy/FL2VA.safetensors").put("default_strength", 0.4))
            .put(new JSONObject().put("name", "legacy/REF2V.safetensors").put("default_strength", 0.5))
            .put(new JSONObject().put("name", "ref2va/explicit.safetensors").put("default_strength", 0.5).put("group", "general"))
            .put(new JSONObject().put("name", "motion.safetensors").put("default_strength", 0.6).put("group", "unknown")));
    var entries = MediaProtocol.parseMediaCatalog(raw).h3Loras();
    var first = entries.get(0);
    assertEquals("ref2va", first.group());
    assertEquals("多图 / 导演推荐 (REF2VA)", first.groupLabel());
    assertEquals(List.of("ref2va", "director"), first.recommendedFor());
    assertEquals("多图参考/导演模式适配", first.note());
    assertEquals(List.of("ref2va", "i2v", "ref2va", "general", "general"),
        entries.stream().map(MediaProtocol.H3Lora::group).toList());
    assertEquals("单图 / 首尾帧推荐 (I2V)", entries.get(1).groupLabel());
    assertEquals(List.of(), entries.get(1).recommendedFor());
    assertEquals("", entries.get(1).note());
    assertEquals("i2v", new MediaProtocol.H3Lora("X/I2V.safetensors", "X", 0.5).group());
    assertEquals("i2v", MediaProtocol.inferLoraGroup("fl2v"));
    assertEquals("general", MediaProtocol.inferLoraGroup("motion"));
  }

  @Test public void h3LoraTaskContextsOrderGroupsWithoutExcludingHybrid() {
    for (String task : List.of("text_to_video", "image_to_video", "first_last", "extend_video"))
      for (String profile : List.of("h3", "h3_eros"))
        assertEquals("fl2va", MediaProtocol.loraTaskContext(task, profile));
    for (String profile : List.of("h3", "h3_eros", "depth"))
      assertEquals("ref2va", MediaProtocol.loraTaskContext("reference_video", profile));
    assertEquals("ref2va", MediaProtocol.loraTaskContext("motion_transfer", "tara"));
    assertEquals("", MediaProtocol.loraTaskContext("motion_transfer", "wan"));
    for (String profile : List.of("h3md_ref", "h3md_ref_eros"))
      assertEquals("director", MediaProtocol.loraTaskContext("director", profile));
    for (String profile : List.of("h3md", "h3md_eros"))
      assertEquals("fl2va", MediaProtocol.loraTaskContext("director", profile));
    assertEquals(List.of("general", "ref2va", "i2v"), MediaProtocol.loraGroupOrder("director"));
    assertEquals(List.of("general", "ref2va", "i2v"), MediaProtocol.loraGroupOrder("ref2va"));
    assertEquals(List.of("general", "i2v", "ref2va"), MediaProtocol.loraGroupOrder("fl2va"));
    assertEquals("ref2va", MediaProtocol.recommendedLoraGroup("director"));
    assertEquals("i2v", MediaProtocol.recommendedLoraGroup("fl2va"));
  }

  @Test public void h3LoraPresetsRequireLiveCatalogStemsAndKeepExactNames() {
    var motion = new MediaProtocol.H3Lora("h3/general/H3_MOTION_BOOSTERV2.SAFETENSORS", "Motion", 0.8);
    var realism = new MediaProtocol.H3Lora("h3\\general\\hmnsfw_v4.safetensors", "Realism", 0.8);
    var reference = new MediaProtocol.H3Lora("h3/ref2va/MysticXXX_MMH3-V5-ref2va.safetensors", "Ref", 0.4);
    var decoy = new MediaProtocol.H3Lora("h3/other/H3_Motion_BoosterV2-extra.safetensors", "Extra", 0.5);
    assertTrue(MediaProtocol.availableLoraPresets(List.of(decoy, realism, reference), "director").isEmpty());
    assertEquals(List.of("动态增强"), MediaProtocol.availableLoraPresets(List.of(motion), "director")
        .stream().map(MediaProtocol.LoraPreset::label).toList());
    var all = List.of(decoy, motion, realism, reference);
    var presets = MediaProtocol.availableLoraPresets(all, "ref2va");
    assertEquals(List.of("动态增强", "综合写实", "多图/导演推荐"), presets.stream().map(MediaProtocol.LoraPreset::label).toList());
    assertEquals(List.of(new MediaProtocol.LoraSelection(motion.name(), 0.6)), presets.get(0).selections());
    assertEquals(List.of(new MediaProtocol.LoraSelection(motion.name(), 0.5),
        new MediaProtocol.LoraSelection(realism.name(), 0.6)), presets.get(1).selections());
    assertEquals(List.of(new MediaProtocol.LoraSelection(motion.name(), 0.5),
        new MediaProtocol.LoraSelection(reference.name(), 0.7)), presets.get(2).selections());
    assertEquals(2, MediaProtocol.availableLoraPresets(all, "fl2va").size());
    assertEquals(2, MediaProtocol.availableLoraPresets(List.of(motion, reference), "director").size());
  }

  @Test public void h3LoraHighWeightWarningIsSoftAndUsesRawStrength() {
    var selected = new ArrayList<MediaProtocol.LoraSelection>();
    assertEquals(0, MediaProtocol.totalLoraStrength(selected), 0);
    selected.add(new MediaProtocol.LoraSelection("first", 1.5));
    selected.add(new MediaProtocol.LoraSelection("second", 1.0));
    assertEquals(2.5, MediaProtocol.totalLoraStrength(selected), 0);
    assertFalse(MediaProtocol.highLoraWeight(selected));
    selected.set(1, new MediaProtocol.LoraSelection("second", 1.1));
    assertTrue(MediaProtocol.highLoraWeight(selected));
    assertTrue(MediaProtocol.validH3Loras(selected));
    assertFalse(MediaProtocol.highLoraWeight(List.of(new MediaProtocol.LoraSelection("a", 0.1),
        new MediaProtocol.LoraSelection("b", 1), new MediaProtocol.LoraSelection("c", 1.3),
        new MediaProtocol.LoraSelection("d", 0.1))));
    selected.clear();
    for (int i=0; i<5; i++) selected.add(new MediaProtocol.LoraSelection("mount"+i, 0.1));
    assertTrue(MediaProtocol.highLoraWeight(selected));
    assertTrue(MediaProtocol.validH3Loras(selected));
    selected.remove(4);
    assertFalse(MediaProtocol.highLoraWeight(selected));
  }

  @Test public void h3CatalogAndReplaySelectionsAreBackwardCompatible() throws Exception {
    JSONObject raw = new JSONObject().put("tasks", new JSONObject()).put("routes", new JSONObject());
    assertTrue(MediaProtocol.parseMediaCatalog(raw).h3Loras().isEmpty());
    raw.put("h3_loras", new JSONArray().put(new JSONObject().put("name", "motion.safetensors")
        .put("label", "Motion Booster").put("default_strength", 0.6)).put(JSONObject.NULL)
        .put(new JSONObject().put("name", "bad").put("default_strength", 3)));
    assertEquals(List.of(new MediaProtocol.H3Lora("motion.safetensors", "Motion Booster", 0.6)),
        MediaProtocol.parseMediaCatalog(raw).h3Loras());
    var selections = List.of(new MediaProtocol.LoraSelection("motion.safetensors", 0.6));
    JSONObject job = new JSONObject().put("capability", "text_to_video").put("profile", "h3_eros")
        .put("loras", MediaProtocol.toLorasJson(selections));
    JSONObject replay = MediaProtocol.replaySnapshot(MediaProtocol.mediaJob(job, false, ""), List.of());
    assertEquals(selections, MediaProtocol.parseLoraSelections(replay.getJSONObject("job").getJSONArray("loras")));
    assertFalse(MediaProtocol.mediaJob(job.put("loras", new JSONArray()), false, "").getJSONObject("job").has("loras"));
  }

  @Test public void h3LoraValidationAndProfileRouting() throws Exception {
    assertTrue(MediaProtocol.validH3Loras(List.of()));
    var six = new ArrayList<MediaProtocol.LoraSelection>();
    for (int i = 0; i < 6; i++) six.add(new MediaProtocol.LoraSelection("lora"+i, i % 2 == 0 ? 0 : 2));
    assertTrue(MediaProtocol.validH3Loras(six));
    six.add(new MediaProtocol.LoraSelection("extra", 1));
    assertFalse(MediaProtocol.validH3Loras(six));
    for (double strength : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -0.1, 2.1})
      assertFalse(MediaProtocol.validH3Loras(List.of(new MediaProtocol.LoraSelection("x", strength))));
    assertFalse(MediaProtocol.validH3Loras(List.of(new MediaProtocol.LoraSelection(" ", 1))));
    assertFalse(MediaProtocol.validH3Loras(List.of(new MediaProtocol.LoraSelection("x", 1), new MediaProtocol.LoraSelection("x", 0))));
    for (String task : List.of("text_to_video","image_to_video","first_last","extend_video","reference_video")) {
      assertTrue(MediaProtocol.supportsH3Loras(task, "h3"));
      assertTrue(MediaProtocol.supportsH3Loras(task, "h3_eros"));
      assertEquals(List.of("h3", "h3_eros"), new ArrayList<>(MediaStudioSection.fallback(task).keySet()).subList(0,2));
    }
    assertTrue(MediaProtocol.supportsH3Loras("motion_transfer", "tara"));
    assertTrue(MediaProtocol.supportsH3Loras("reference_video", "depth"));
    assertTrue(MediaProtocol.supportsH3Loras("director", "h3md_ref_eros"));
    assertFalse(MediaProtocol.supportsH3Loras("motion_transfer", "wan"));
    assertFalse(MediaProtocol.supportsH3Loras("text_to_image", "h3"));
    assertFalse(MediaProtocol.supportsH3Loras("video.studio", "h3"));
    assertEquals("H3 Eros Max", MediaStudioSection.profileName("director", "h3md_ref_eros"));
    assertThrows(IllegalArgumentException.class, () -> MediaProtocol.toLorasJson(six));
  }

  @Test public void fitDimensionsMatchesCommonSourceRatiosAndBudgets() {
    assertArrayEquals(new int[]{512,768}, MediaProtocol.fitDimensions(1024,1536,true));
    assertArrayEquals(new int[]{480,864}, MediaProtocol.fitDimensions(1080,1920,true));
    assertArrayEquals(new int[]{864,480}, MediaProtocol.fitDimensions(1920,1080,true));
    assertArrayEquals(new int[]{640,640}, MediaProtocol.fitDimensions(1024,1024,true));
    assertArrayEquals(new int[]{832,1248}, MediaProtocol.fitDimensions(1024,1536,false));
    assertArrayEquals(new int[]{1024,1024}, MediaProtocol.fitDimensions(100,100,false));
  }

  @Test public void fitDimensionsRejectsInvalidSourcesAndKeepsExtremeRatiosValid() {
    assertNull(MediaProtocol.fitDimensions(0,100,true));
    assertNull(MediaProtocol.fitDimensions(100,0,false));
    assertNull(MediaProtocol.fitDimensions(-1,100,false));
    assertNull(MediaProtocol.fitDimensions(100,-1,true));
    assertArrayEquals(new int[]{320,1536}, MediaProtocol.fitDimensions(1,Integer.MAX_VALUE,true));
    assertArrayEquals(new int[]{1536,320}, MediaProtocol.fitDimensions(Integer.MAX_VALUE,1,false));
    for (int w : new int[]{1,320,720,1024,1920,4096,Integer.MAX_VALUE})
      for (int h : new int[]{1,320,720,1024,1920,4096,Integer.MAX_VALUE})
        for (boolean video : new boolean[]{false,true}) {
          int[] fitted = MediaProtocol.fitDimensions(w,h,video);
          assertTrue(MediaProtocol.validDimensions(fitted[0],fitted[1]));
          assertArrayEquals(fitted,MediaProtocol.fitDimensions(w,h,video));
        }
  }

  @Test public void dimensionSourceSlotsRespectTaskProfileAndPriority() {
    var draft = new MediaStudioSection.Draft();
    assertTrue(MediaStudioSection.dimensionSourceSlots("text_to_image",draft).isEmpty());
    assertTrue(MediaStudioSection.dimensionSourceSlots("text_to_video",draft).isEmpty());
    for (String task : List.of("image_to_image","multi_image","image_to_video","first_last",
        "reference_video","extend_video","motion_transfer"))
      assertFalse(MediaStudioSection.dimensionSourceSlots(task,draft).isEmpty());
    var asset = new MediaPayload.Slot(new File("fixture.jpg"),"image/jpeg");
    draft.slots.put("actor",asset);
    draft.slots.put("video",new MediaPayload.Slot(new File("fixture.mp4"),"video/mp4"));
    assertEquals("video",MediaStudioSection.dimensionSourceSlot("motion_transfer",draft));
    draft.slots.remove("video");
    assertEquals("actor",MediaStudioSection.dimensionSourceSlot("motion_transfer",draft));
    draft.slots.put("ref5",asset);
    assertEquals("ref5",MediaStudioSection.dimensionSourceSlot("reference_video",draft));
    draft.profile="depth";
    assertEquals("actor",MediaStudioSection.dimensionSourceSlot("reference_video",draft));
    draft.slots.put("image",asset);
    draft.profile="qwen";
    assertNull(MediaStudioSection.dimensionSourceSlot("image_to_image",draft));
  }

  @Test public void retrySpecRoundTripStripsCredentialsAndStudioConsent() throws Exception {
    JSONObject studio = new JSONObject().put("task","video.studio").put("mode","swap")
        .put("consent",true).put("authorization","fixture-private-value").put("prompt","hello fixture-private-value");
    JSONObject body = MediaProtocol.studioJob(studio);
    JSONObject spec = new JSONObject().put("type","media").put("kind","studio").put("body",body)
        .put("fileSlots",new JSONObject().put("video",new JSONObject().put("filename","reference-example.mp4").put("mime","video/mp4")));
    JSONObject snapshot = MediaProtocol.replaySnapshot(spec,List.of("fixture-private-value"));
    assertTrue(studio.getBoolean("consent"));
    assertFalse(snapshot.toString().contains("fixture-private-value"));
    assertFalse(snapshot.getJSONObject("body").getJSONObject("job").has("consent"));
    assertFalse(snapshot.getJSONObject("body").getJSONObject("job").has("authorization"));
    PrismApp.Job job = new PrismApp.Job();
    job.id="job_1"; job.base="https://example.test"; job.url="https://example.test/v1/jobs/job_1";
    job.mode="text"; job.prompt="hello"; job.model="studio"; job.status="failed"; job.retrySpec=snapshot;
    JSONObject serialized=job.json();
    PrismApp.Job restored=PrismApp.Job.parse(new JSONObject(serialized.toString()),new File("."));
    assertEquals(snapshot.toString(),restored.retrySpec.toString());
    serialized.remove("retrySpec");
    assertNull(PrismApp.Job.parse(serialized,new File(".")).retrySpec);
  }

  @Test public void videoAndBodyLimitsFollowModeAndCatalog() throws Exception {
    for (String mode : List.of("swap","refine","upscale")) {
      var limit=MediaProtocol.videoLimits(null,mode);
      assertEquals(300000,limit.durationMs());
      assertEquals(9000,limit.frames());
      assertEquals(2073600,limit.pixels());
      assertEquals(2048,limit.edge());
    }
    assertEquals(20000,MediaProtocol.videoLimits(null,"wan_refine").durationMs());
    assertEquals(480,MediaProtocol.videoLimits(null,"wan_refine").frames());
    assertEquals(250,MediaProtocol.videoLimits(null,null).frames());
    assertEquals(128L*1048576,MediaProtocol.maxBodyBytes(null));
    var catalog=MediaProtocol.parseMediaCatalog(new JSONObject()
        .put("tasks",new JSONObject()).put("routes",new JSONObject())
        .put("limits",new JSONObject().put("studio_max_seconds",180).put("max_body_bytes",100L*1048576)));
    assertEquals(180000,MediaProtocol.videoLimits(catalog,"swap").durationMs());
    assertEquals(20000,MediaProtocol.videoLimits(catalog,"wan_refine").durationMs());
    assertEquals(100L*1048576,MediaProtocol.maxBodyBytes(catalog));
  }
  @Test public void standaloneVideoUpscaleUsesStreamingInputLimits() throws Exception {
    var limits = MediaProtocol.videoLimitsForTask(null, "video_upscale", null);
    assertEquals(300000, limits.durationMs());
    assertEquals(9000, limits.frames());
    assertEquals(2073600, limits.pixels());
    assertEquals(2048, limits.edge());
    var catalog = MediaProtocol.parseMediaCatalog(new JSONObject().put("tasks", new JSONObject())
        .put("routes", new JSONObject()).put("limits", new JSONObject().put("studio_max_seconds", 120)));
    assertEquals(MediaProtocol.videoLimits(catalog, "upscale"),
        MediaProtocol.videoLimitsForTask(catalog, "video_upscale", "swap"));
    assertEquals(120000, MediaProtocol.videoLimitsForTask(catalog, "video_upscale", null).durationMs());
    assertEquals(250, MediaProtocol.videoLimitsForTask(catalog, "extend_video", "upscale").frames());
    assertEquals(480, MediaProtocol.videoLimitsForTask(catalog, "video.studio", "wan_refine").frames());
  }

  @Test public void gpuLabelPrefersUpscaleAllocationAndFallsBackToGeneration() throws Exception {
    JSONObject result = new JSONObject().put("gpus", new JSONArray(List.of(0, 1)))
        .put("upscaleGpus", new JSONArray(List.of(2, 3, 4)));
    JSONObject meta = new JSONObject().put("upscaleGpus", new JSONArray(List.of(0, 1, 2, 3)));
    assertEquals("并行 3 卡", MediaProtocol.parallelGpuLabel(result, meta));
    result.put("upscaleGpus", new JSONArray());
    assertEquals("并行 4 卡", MediaProtocol.parallelGpuLabel(result, meta));
    meta.put("upscaleGpus", "invalid");
    assertEquals("并行 2 卡", MediaProtocol.parallelGpuLabel(result, meta));
    assertEquals("并行 1 卡", MediaProtocol.parallelGpuLabel(null,
        new JSONObject().put("upscaleGpus", new JSONArray(List.of(5)))));
    assertEquals("", MediaProtocol.parallelGpuLabel(null, new JSONObject().put("gpus", new JSONArray())));
  }
  @Test public void parsesCatalogAndModels() throws Exception {
    JSONObject task = new JSONObject().put("capability", "reference_video").put("profile", "h3")
        .put("default", true).put("preferred", "H3").put("slots", new JSONArray(List.of("ref0")))
        .put("params", new JSONArray(List.of("frames"))).put("l20", "run").put("size", new JSONArray(List.of(512, 320)));
    JSONObject json = new JSONObject().put("version", 3)
        .put("tasks", new JSONObject().put("video.reference", task))
        .put("routes", new JSONObject().put("reference_video", new JSONObject().put("h3", "video.reference")))
        .put("studio", new JSONObject().put("http_configured", true))
        .put("llm", new JSONObject().put("http_configured", true))
        .put("upscale_modes", new JSONArray(List.of("restore", "alternate", "fast")))
        .put("extractor_ready", true).put("multi_image_max", 6).put("director_max_characters", 8);
    MediaProtocol.MediaCatalog c = MediaProtocol.parseMediaCatalog(json);
    assertEquals("3", c.version());
    assertSame(task, c.task("reference_video", "h3"));
    assertNull(c.task("reference_video", "missing"));
    assertTrue(c.studio().getBoolean("http_configured"));
    assertTrue(c.extractorReady());
    assertEquals(6, c.multiImageMax());
    assertEquals(8, c.directorMaxCharacters());
    assertEquals(List.of("restore", "alternate", "fast"), c.upscaleModes());
    MediaProtocol.LlmCatalog llm = MediaProtocol.parseLlmCatalog(new JSONObject(
        "{\"models\":[{\"id\":\"27b\",\"repo\":\"test/repo\",\"gpus_required\":2,\"ready\":true,\"runnable\":false}],\"updatedAt\":\"now\"}"));
    assertEquals("now", llm.updatedAt());
    assertEquals("27b", llm.models().get(0).id());
    assertEquals(2, llm.models().get(0).gpusRequired());
    assertTrue(llm.models().get(0).ready());
    assertFalse(llm.models().get(0).runnable());
  }
  @Test public void requestsFollowEnvelope() throws Exception {
    JSONObject spec = new JSONObject().put("capability", "reference_video").put("profile", "h3").put("frames", 39);
    JSONObject media = MediaProtocol.mediaJob(spec, true, "restore");
    assertEquals("media", media.getString("kind"));
    assertEquals("reference_video", media.getJSONObject("job").getString("capability"));
    assertTrue(media.getJSONObject("upscale").getBoolean("enabled"));
    assertFalse(MediaProtocol.mediaJob(spec, false, null).has("upscale"));
    assertFalse(media.getJSONObject("job").has("assets"));
    JSONObject director = new JSONObject().put("capability", "director").put("profile", "h3md_ref")
        .put("characters", new JSONArray().put(new JSONObject().put("id", "alice").put("name", "Alice").put("slot", "ref0")))
        .put("shots", new JSONArray().put(new JSONObject().put("prompt", "scene").put("frames", 39).put("images", new JSONArray().put("alice"))));
    assertEquals("alice", MediaProtocol.mediaJob(director, false, null).getJSONObject("job").getJSONArray("shots").getJSONObject(0).getJSONArray("images").getString(0));
    assertThrows(IllegalArgumentException.class, () -> MediaProtocol.mediaJob(new JSONObject().put("assets", new JSONArray()), false, null));
    JSONObject studio = new JSONObject().put("task", "video.studio").put("mode", "swap").put("consent", true)
        .put("upscale", false).put("algorithm", "v4").put("variant", "1a");
    assertEquals("studio", MediaProtocol.studioJob(studio).getString("kind"));
    assertThrows(IllegalArgumentException.class, () -> MediaProtocol.studioJob(studio.put("consent", false)));
    assertEquals(16384,MediaProtocol.llmJob("27b","long script",16384,null,false).getJSONObject("job").getInt("max_tokens"));
    JSONObject llm = MediaProtocol.llmJob("27b", "prompt", 1024, "system", false);
    assertEquals("llm", llm.getString("kind"));
    assertEquals(1024, llm.getJSONObject("job").getInt("max_tokens"));
    assertFalse(llm.getJSONObject("job").getBoolean("enable_thinking"));
    assertEquals("system", llm.getJSONObject("job").getString("system_prompt"));
    assertEquals("share", MediaProtocol.extractRequest("share").getString("text"));
  }
  @Test public void validationAndSafeLabels() {
    assertTrue(MediaProtocol.validH3Frames(39));
    assertTrue(MediaProtocol.validH3Frames(243));
    assertFalse(MediaProtocol.validH3Frames(38));
    assertFalse(MediaProtocol.validH3Frames(40));
    assertFalse(MediaProtocol.validH3Frames(260));
    assertTrue(MediaProtocol.validWanFrames(41, true));
    assertTrue(MediaProtocol.validWanFrames(81, true));
    assertFalse(MediaProtocol.validWanFrames(85, true));
    assertTrue(MediaProtocol.validWanFrames(177, false));
    assertFalse(MediaProtocol.validWanFrames(176, false));
    assertFalse(MediaProtocol.validWanFrames(37, false));
    assertTrue(MediaProtocol.validDirectorFrames(243, 243));
    assertTrue(MediaProtocol.validDirectorFrames(243, 243, 39));
    assertFalse(MediaProtocol.validDirectorFrames(java.util.stream.IntStream.generate(() -> 243).limit(60).toArray()));
    assertFalse(MediaProtocol.validDirectorFrames());
    assertTrue(MediaProtocol.validDimensions(1536, 800));
    assertFalse(MediaProtocol.validDimensions(1536, 832));
    assertFalse(MediaProtocol.validDimensions(321, 320));
    assertFalse(MediaProtocol.validDimensions(288, 320));
    assertFalse(MediaProtocol.validDimensions(1568, 320));
    for (String status : List.of("completed", "failed", "cancelled")) assertTrue(MediaProtocol.terminal(status));
    for (String status : List.of("queued", "running", "upscaling", "needs_input")) assertFalse(MediaProtocol.terminal(status));
    for (String code : List.of("UNAUTHORIZED", "WRONG_CREDENTIAL", "NOT_READY", "ASSET_ERROR",
        "INFERENCE_ERROR", "EXTRACT_TIMEOUT", "EXTRACT_UNSUPPORTED_URL", "L20_BAD", "private raw message")) {
      String message = MediaProtocol.describeError(code);
      assertFalse(message.contains("L20"));
      assertFalse(message.contains(code));
    }
    assertFalse(MediaProtocol.stageLabel("L20").contains("L20"));
  }
  @Test public void apiRoutesAndSuppressesRawErrors() throws Exception {
    String base = "https://example.org/services/media";
    Api.Transport transport = (URI url, String method, String token, byte[] body, int limit) -> {
      assertEquals("normal", token);
      if (url.getPath().endsWith("/extract/video")) {
        assertEquals("POST", method);
        return new Api.Reply(202, "{\"jobId\":\"abc\",\"statusUrl\":\"/v1/jobs/abc\",\"status\":\"queued\"}".getBytes(StandardCharsets.UTF_8));
      }
      if (url.getPath().endsWith("/cancel")) return new Api.Reply(200, "{}".getBytes(StandardCharsets.UTF_8));
      return new Api.Reply(403, "RAW PRIVATE ERROR".getBytes(StandardCharsets.UTF_8));
    };
    MediaApi api = new MediaApi(base, "normal", transport);
    assertEquals("abc", api.submitExtract("share").getString("jobId"));
    api.cancel("/v1/jobs/abc", "normal");
    Api.Failure error = assertThrows(Api.Failure.class, () -> api.poll("/v1/jobs/abc", "normal"));
    assertEquals(403, error.status);
    assertFalse(error.getMessage().contains("RAW"));
    assertThrows(IllegalArgumentException.class, () -> api.poll("https://evil.example/v1/jobs/abc", "normal"));
    assertThrows(IllegalArgumentException.class, () -> api.poll("/v1/jobs/abc/artifacts/0", "normal"));
    assertThrows(IllegalArgumentException.class, () -> new MediaApi("http://example.org", "normal"));
  }

  @Test public void oldJobHistoryDefaultsToCodex() throws Exception {
    JSONObject old = new JSONObject("{\"id\":\"abc\",\"base\":\"https://example.org\",\"url\":\"/v1/jobs/abc\",\"mode\":\"text\",\"prompt\":\"test\",\"model\":\"model\",\"status\":\"completed\",\"created\":1}");
    PrismApp.Job job = PrismApp.Job.parse(old, new File("."));
    assertEquals("codex", job.engine);
    assertFalse(job.upscaled);
    assertEquals("test", job.prompt);
    job.engine = "media"; job.kind = "studio"; job.upscaled = true;
    job.mediaMeta.put("width", 512);
    PrismApp.Job reloaded = PrismApp.Job.parse(job.json(), new File("."));
    assertEquals("studio", reloaded.kind);
    assertTrue(reloaded.upscaled);
    assertEquals(512, reloaded.mediaMeta.getInt("width"));
  }
  @Test public void multiGpuStatusSelectionAndCompletedBadge() throws Exception {
    var missing = new MediaProtocol.LlmModel("missing", "", 7, false, false);
    var blocked = new MediaProtocol.LlmModel("blocked", "", 3, true, false);
    var ready = new MediaProtocol.LlmModel("ready", "", 1, true, true);
    var second = new MediaProtocol.LlmModel("second", "", 2, true, true);
    var catalog = new MediaProtocol.LlmCatalog(List.of(missing, blocked, ready, second), "", new JSONObject());
    assertEquals("单卡起步 · 多卡自动加速", MediaProtocol.gpuLabel(ready));
    assertEquals("至少 3 卡 · 自动多卡并行", MediaProtocol.gpuLabel(blocked));
    assertEquals("下载中 / 未下载", MediaProtocol.llmStatusLabel(missing));
    assertEquals("可用卡数不足", MediaProtocol.llmStatusLabel(blocked));
    assertEquals("已就绪", MediaProtocol.llmStatusLabel(ready));
    assertEquals("ready", MediaProtocol.selectLlmModel(catalog, ""));
    assertEquals("ready", MediaProtocol.selectLlmModel(catalog, "missing"));
    assertEquals("second", MediaProtocol.selectLlmModel(catalog, "second"));
    assertEquals("", MediaProtocol.selectLlmModel(null, "ready"));
    JSONObject meta = new JSONObject().put("gpus", new JSONArray(List.of(0,1,2,3,4,5,6,7)));
    JSONObject result = new JSONObject().put("gpus", new JSONArray(List.of(2,5)));
    assertEquals("并行 2 卡", MediaProtocol.parallelGpuLabel(result, meta));
    assertEquals("并行 8 卡", MediaProtocol.parallelGpuLabel(new JSONObject(), meta));
    assertEquals("", MediaProtocol.parallelGpuLabel(new JSONObject(), null));
    for (var model : catalog.models()) {
      assertFalse(MediaProtocol.gpuLabel(model).contains("L20"));
      assertFalse(MediaProtocol.llmStatusLabel(model).contains("L20"));
    }
    assertFalse(MediaProtocol.parallelGpuLabel(result, meta).contains("L20"));
  }
  @Test public void studioErrorsAreExplicitAndSafe() {
    String[] codes = {"REF_NO_FACE","REF_MULTIPLE_FACES","REF_OVERSIZE","VIDEO_NO_FACE","VIDEO_LIMIT","OUTPUT_LIMIT"};
    String[] hints = {"参考图未检测到清晰人脸","多张人脸","800 万像素","视频中未检测到可用人脸","分辨率、帧数或时长","成片体积"};
    for (int i = 0; i < codes.length; i++) {
      assertTrue(MediaProtocol.isStudioError(codes[i]));
      assertTrue(MediaProtocol.describeError(codes[i]).contains(hints[i]));
    }
    assertFalse(MediaProtocol.isStudioError("raw private error"));
  }

  @Test public void extractErrorsMatchDesktopExactly() throws Exception {
    Map<String,String> messages=Map.of(
        "EXTRACT_CHALLENGE_OR_BLOCKED","抖音限制了无登录自动提取（需要登录或验证），请先在抖音保存视频后直接导入",
        "EXTRACT_UNSUPPORTED_URL","链接格式不支持，请粘贴公开的抖音视频分享链接",
        "EXTRACT_TOO_LARGE","该视频超过 48 MiB 提取上限，请先保存到本地裁剪后导入",
        "EXTRACT_TIMEOUT","视频提取超时，请稍后重试或直接导入本地视频",
        "EXTRACT_TOOL_MISSING","服务端视频提取环境暂不可用，请直接导入本地视频",
        "EXTRACT_RAM_UNAVAILABLE","服务端视频提取环境暂不可用，请直接导入本地视频",
        "EXTRACT_FAILED","视频提取失败，请检查链接是否有效或直接导入本地视频");
    for(var entry:messages.entrySet()) {
      String code=entry.getKey();
      assertTrue(MediaProtocol.isExtractError(code));
      assertEquals(entry.getValue(),MediaProtocol.describeError(code));
      assertEquals(code,MediaProtocol.extractErrorCode(new JSONObject().put("result",
          new JSONObject().put("error",new JSONObject().put("code",code)))));
      assertEquals(code,MediaProtocol.extractErrorCode(new JSONObject().put("errorCode",code)));
      Api.Transport transport=(url,method,token,body,limit)->new Api.Reply(403,new byte[0],code);
      MediaApi api=new MediaApi("https://example.org", "fixture",transport);
      Api.Failure failure=assertThrows(Api.Failure.class,()->api.submitExtract("share"));
      assertEquals(code,failure.code);
      assertEquals(entry.getValue()+"（HTTP 403）（错误码："+code+"）",failure.getMessage());
      JSONObject history=new JSONObject().put("id","abc").put("base","https://example.org")
          .put("url","/v1/jobs/abc").put("mode","text").put("prompt","share").put("model","")
          .put("status","failed").put("created",1).put("kind","extract").put("engine","media")
          .put("message","旧描述").put("result",new JSONObject().put("errorCode",code));
      assertEquals(entry.getValue(),PrismApp.Job.parse(history,new File(".")).message);
    }
    assertEquals("UNKNOWN_PRIVATE_VALUE",MediaProtocol.extractErrorCode(new JSONObject().put("errorCode","UNKNOWN_PRIVATE_VALUE")));
    assertEquals("EXTRACT_FAILED",MediaProtocol.extractErrorCode(new JSONObject().put("errorCode","UNKNOWN_PRIVATE_VALUE"),"UNKNOWN_PRIVATE_VALUE"));
  }

  @Test public void comprehensiveActionableErrorsAndAliases() throws Exception {
    Map<String,String> examples = Map.of(
        "EMPTY","max_tokens", "BUSY","GPU 算力", "OOM","显存", "STARTUP_TIMEOUT","首次冷启动",
        "WORKER_ERROR","切换其他模型", "SEGMENT_FAILED","减少单次镜头数", "DIRECT_EMPTY_IMAGE","版权 IP",
        "CONTEXT_LENGTH_EXCEEDED","分段生成", "CONTENT_POLICY","内容策略");
    for (var entry : examples.entrySet()) {
      String code=entry.getKey(), message=MediaProtocol.describeError(code);
      assertTrue(code, message.contains(entry.getValue()));
      JSONObject result=TaskFailure.failureResultForKind(new JSONObject().put("errorCode",code), false);
      assertEquals(code,result.getString("errorCode"));
      assertEquals(message+"（错误码："+code+"）",result.getString("errorMessage"));
    }
    for (String alias : List.of("CUDA_OOM","GPU_OOM","OUT_OF_MEMORY","INSUFFICIENT_GPUS","NO_GPU"))
      assertEquals(MediaProtocol.describeError("OOM"),MediaProtocol.describeError(alias));
    assertEquals(MediaProtocol.describeError("EMPTY"),MediaProtocol.describeError("DIRECT_EMPTY_TEXT"));
    assertEquals(MediaProtocol.describeError("QUEUE_FULL"),MediaProtocol.describeError("JOB_BUFFER_FULL"));
    assertTrue(MediaProtocol.showThinkingWarning("RPRMAX-local",true));
    assertFalse(MediaProtocol.showThinkingWarning("rprmax",false));
    assertFalse(MediaProtocol.showThinkingWarning("abliterix",true));
    assertFalse(MediaProtocol.showThinkingWarning(null,true));
  }

  @Test public void boundedTransferReportsByteCounts() throws Exception {
    byte[] data = new byte[150000];
    java.util.List<Long> updates = new java.util.ArrayList<>();
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    long copied = MediaApi.copyBounded(new java.io.ByteArrayInputStream(data), out, data.length, data.length,
        (done,total) -> { assertEquals(data.length,total); updates.add(done); });
    assertEquals(data.length,copied);
    assertEquals(java.util.List.of(0L,65536L,131072L,150000L),updates);
    updates.clear();
    assertArrayEquals(data, Api.readLimited(new java.io.ByteArrayInputStream(data),data.length,data.length,
        (done,total) -> { assertEquals(data.length,total); updates.add(done); }));
    assertEquals(java.util.List.of(0L,65536L,131072L,150000L),updates);
  }
}
