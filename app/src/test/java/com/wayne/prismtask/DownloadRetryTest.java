package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class DownloadRetryTest {
  @Test public void failedLegacyJobsAndMissingCompletedFilesCanRedownload() throws Exception {
    PrismApp.Job job = new PrismApp.Job();
    job.status = "failed";
    job.stage = "下载失败";
    job.url = "/v1/jobs/original";
    assertTrue(PrismApp.canRedownload(job));
    job.stage = "缓存已过期";
    assertFalse(PrismApp.canRedownload(job));
    job.stage = "下载失败";
    job.url = "";
    assertFalse(PrismApp.canRedownload(job));
    job.status = "completed";
    job.result.put("artifacts", new JSONArray().put(new JSONObject().put("index", 0)));
    assertTrue(PrismApp.canRedownload(job));
    File artifact = File.createTempFile("artifact", ".mp4");
    try {
      job.files.add(artifact);
      assertFalse(PrismApp.canRedownload(job));
      assertTrue(artifact.delete());
      assertTrue(PrismApp.canRedownload(job));
    } finally { artifact.delete(); }
    job.status = "downloading";
    assertFalse(PrismApp.canRedownload(job));
  }

  @Test public void firstIncompleteTransferRetriesWithoutResubmitting() throws Exception {
    AtomicInteger attempts = new AtomicInteger(), pauses = new AtomicInteger();
    assertEquals("artifact", DownloadRetry.run(() -> {
      if (attempts.incrementAndGet() == 1) throw new IOException("产物下载不完整");
      return "artifact";
    }, pauses::incrementAndGet));
    assertEquals(2, attempts.get());
    assertEquals(1, pauses.get());
  }

  @Test public void retryIsBoundedAndHttpTerminalFailuresAreNotRetried() {
    AtomicInteger attempts = new AtomicInteger(), pauses = new AtomicInteger();
    assertThrows(Api.Failure.class, () -> DownloadRetry.run(() -> {
      attempts.incrementAndGet();
      throw new Api.Failure(502, "bad gateway");
    }, pauses::incrementAndGet));
    assertEquals(3, attempts.get());
    assertEquals(2, pauses.get());
    for (int status : new int[]{401,403,404,410}) {
      attempts.set(0);
      Api.Failure error = assertThrows(Api.Failure.class, () -> DownloadRetry.run(() -> {
        attempts.incrementAndGet();
        throw new Api.Failure(status, "unavailable");
      }, () -> fail("must not retry HTTP "+status)));
      assertEquals(1, attempts.get());
      assertEquals(status == 404 || status == 410, DownloadRetry.expired(error));
    }
  }
}
