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

  @Test public void snapsAndPlansClosestValidTotals() {
    assertEquals(39, snapH3Frames(Integer.MIN_VALUE));
    assertEquals(243, snapH3Frames(Integer.MAX_VALUE));
    assertEquals(39, snapH3Frames(47));
    assertEquals(56, snapH3Frames(48));
    assertEquals(124, snapH3Frames(120));
    for (int sec : new int[]{5, 10, 15, 20}) {
      for (int count = 0; count <= 6; count++) {
        List<Integer> plan = planShotFrames(sec, count);
        assertTrue(plan.size() >= 1 && plan.size() <= 6);
        if (count > 0) assertEquals(count, plan.size());
        assertTrue(MediaProtocol.validDirectorFrames(plan.stream().mapToInt(Integer::intValue).toArray()));
        int total = plan.stream().mapToInt(Integer::intValue).sum();
        int best = Integer.MAX_VALUE;
        for (int k = count == 0 ? 1 : count; k <= (count == 0 ? 6 : count); k++)
          for (int n = 0; n <= 12*k && 39*k+17*n <= 500; n++) best = Math.min(best, Math.abs(sec*24-39*k-17*n));
        assertEquals(best, Math.abs(sec*24-total));
      }
    }
  }

  @Test public void promptBuildersIncludeVisualGuidanceAndBudget() {
    String forbidden = "L" + "20";
    String director = buildDirectorScriptPrompt("Island " + forbidden, characters, 20, 4, "animation");
    String kids = buildKidsExpansionPrompt("汪汪队和小马宝莉一起探险", characters, 10, "明快");
    for (String prompt : List.of(director, kids)) {
      for (String value : List.of("Chase", "Rainbow Dash", "<Picture 1>", "<Picture 2>", "5+17n", "500", "\"shots\"", "\"characters\""))
        assertTrue(value, prompt.contains(value));
      assertFalse(prompt.contains(forbidden));
    }
    String ip = buildIpCharacterPrompt("Pony", "Rainbow Dash", "blue and rainbow");
    assertTrue(ip.contains("Pony") && ip.contains("Rainbow Dash") && ip.contains("blue and rainbow"));
    assertFalse(ip.contains(forbidden));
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
      assertEquals(List.of("dash"), result.shots().get(1).characterIds());
      assertEquals(124, result.shots().get(0).frames());
      assertEquals(39, result.shots().get(1).frames());
    }
  }

  @Test public void capsExcessiveFramesAndShotCount() throws Exception {
    JSONArray shots = new JSONArray();
    for (int i = 0; i < 9; i++) shots.put(new JSONObject().put("prompt", "scene " + i).put("frames", 250));
    ParsedScript result = parseGeneratedScript(new JSONObject().put("shots", shots).toString(), characters, 20);
    assertTrue(result.structured());
    assertEquals(6, result.shots().size());
    assertTrue(MediaProtocol.validDirectorFrames(result.shots().stream().mapToInt(DirectorShot::frames).toArray()));
    assertTrue(totalFrames(result.shots()) > 483);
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
    assertThrows(IllegalArgumentException.class, () -> buildDirectorJob(characters,Collections.nCopies(3,new DirectorShot("scene",243,List.of())),832,480,null));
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
