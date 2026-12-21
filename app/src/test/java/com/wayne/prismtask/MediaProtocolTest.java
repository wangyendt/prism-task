package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;
import org.junit.Test;

public class MediaProtocolTest {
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
    assertFalse(MediaProtocol.validDirectorFrames(243, 243, 39));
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
}
