package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.json.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RetryReferencesTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();

  private static PrismApp.Job job(String engine, String kind) {
    PrismApp.Job job = new PrismApp.Job();
    job.id = "test_job";
    job.base = "https://example.test";
    job.url = job.base + "/v1/jobs/" + job.id;
    job.mode = "text";
    job.prompt = "hello";
    job.model = "model";
    job.engine = engine;
    job.kind = kind;
    job.status = "failed";
    return job;
  }

  @Test public void legacyCodexEditCopiesSurvivingImagesWithoutChangingHistory() throws Exception {
    File history = temporary.newFolder("history");
    File inputs = temporary.newFolder("inputs");
    File photo = new File(history, "reference-one.png");
    byte[] bytes = {1, 2, 3, 4};
    Files.write(photo.toPath(), bytes);
    PrismApp.Job job = job("codex", "codex");
    job.references.add(photo);
    job.references.add(new File(history, "reference-missing.jpg"));
    job = PrismApp.Job.parse(job.json(), history);
    assertNull(job.retrySpec);
    assertFalse(PrismApp.canRetry(job, history));
    List<PrismApp.InputImage> recovered = PrismApp.copyRetryImages(job, history, inputs);
    assertEquals(1, recovered.size());
    PrismApp.InputImage image = recovered.get(0);
    assertEquals("image/png", image.mime());
    assertEquals(bytes.length, image.bytes());
    assertNotEquals(photo, image.file());
    assertArrayEquals(bytes, Files.readAllBytes(image.file().toPath()));
    Files.delete(image.file().toPath());
    assertTrue(photo.isFile());
  }

  @Test public void savedRetrySnapshotsRemainReplayableAfterFailureOrCancellationAndReload() throws Exception {
    File history = temporary.newFolder("history");
    File image = new File(history, "reference-image.png");
    File video = new File(history, "reference-video.mp4");
    Files.write(image.toPath(), new byte[]{1});
    Files.write(video.toPath(), new byte[]{2});
    JSONObject imgRef = new JSONObject().put("filename", image.getName()).put("mime", "image/png").put("name", "original.png");
    JSONObject vidRef = new JSONObject().put("filename", video.getName()).put("mime", "video/mp4");
    for (String kind : List.of("codex", "media", "studio", "llm", "extract", "workflow")) {
      PrismApp.Job job = job(kind, kind.equals("workflow") ? "media" : kind);
      JSONObject retry;
      if (kind.equals("codex")) {
        job.references.add(image);
        retry = new JSONObject().put("type", "codex").put("mode", "vision")
            .put("prompt", job.prompt).put("model", job.model)
            .put("references", new JSONArray().put(imgRef));
      } else if (kind.equals("extract")) {
        retry = new JSONObject().put("type", "extract").put("text", job.prompt);
      } else {
        JSONObject slots = new JSONObject();
        if (!kind.equals("llm")) {
          job.references.add(image);
          slots.put(kind.equals("studio") || kind.equals("workflow") ? "ref0" : "image", imgRef);
        }
        if (kind.equals("studio")) {
          job.references.add(video);
          slots.put("video", vidRef);
        }
        JSONObject body = new JSONObject().put("job", new JSONObject().put("prompt", job.prompt));
        retry = new JSONObject().put("type", "media").put("kind", job.kind).put("body", body).put("fileSlots", slots);
      }
      job.retrySpec = MediaProtocol.replaySnapshot(retry, List.of());
      for (String status : List.of("failed", "cancelled", "running")) {
        job.status = status;
        PrismApp.Job restored = PrismApp.Job.parse(job.json(), history);
        assertEquals(kind + "/" + status, !status.equals("running"), PrismApp.canRetry(restored, history));
      }
    }
    PrismApp.Job codex = job("codex", "codex");
    codex.references.add(image);
    codex.retrySpec = new JSONObject().put("type", "codex").put("references", new JSONArray().put(imgRef));
    List<PrismApp.InputImage> recovered = PrismApp.copyRetryImages(codex, history, temporary.newFolder("inputs"));
    assertEquals("original.png", recovered.get(0).name());
    Files.delete(image.toPath());
    assertFalse(PrismApp.canRetry(codex, history));
  }
}
