package com.wayne.prismtask;

import static org.junit.Assert.*;
import static com.wayne.prismtask.MediaCatalogRefresh.Decision.*;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.Test;

public class MediaCatalogRefreshTest {
  private static MediaProtocol.MediaCatalog catalog(String version) throws Exception {
    return MediaProtocol.parseMediaCatalog(new JSONObject().put("version", version)
        .put("tasks", new JSONObject()).put("routes", new JSONObject()));
  }

  @Test public void startupRequiresTokenAndRespectsCooldown() {
    long now = 100_000;
    assertEquals(START, MediaCatalogRefresh.decision(false,false,true,false,true,0,now));
    assertEquals(UNCONFIGURED, MediaCatalogRefresh.decision(false,false,false,false,true,0,now));
    assertEquals(SKIP, MediaCatalogRefresh.decision(true,false,true,false,true,0,now));
    assertEquals(SKIP, MediaCatalogRefresh.decision(false,true,true,false,true,0,now));
    assertEquals(SKIP, MediaCatalogRefresh.decision(false,false,true,false,true,now-59_999,now));
    assertEquals(START, MediaCatalogRefresh.decision(false,false,true,false,true,now-60_000,now));
    assertEquals(THROTTLED, MediaCatalogRefresh.decision(false,false,true,true,false,now-14_999,now));
    assertEquals(START, MediaCatalogRefresh.decision(false,false,true,true,false,now-15_000,now));
  }

  @Test public void silentSuccessUpdatesCatalogOnlyOnMainAndNotifiesOnlyOnChange() throws Exception {
    Queue<Runnable> worker = new ArrayDeque<>(), main = new ArrayDeque<>();
    MediaProtocol.MediaCatalog old = catalog("cached"), same = catalog("cached"), changed = catalog("new");
    MediaProtocol.MediaCatalog[] current = {old};
    int[] resets = {0}, notifications = {0};
    for (var fetched : new MediaProtocol.MediaCatalog[]{same, changed}) {
      MediaProtocol.MediaCatalog before = current[0];
      MediaCatalogRefresh.fetch(worker::add, main::add, () -> fetched, true, () -> resets[0]++, value -> {
        if (MediaCatalogRefresh.shouldEmit(current[0], value, true)) notifications[0]++;
        current[0] = value;
      }, error -> fail("Unexpected error"));
      assertSame(before, current[0]);
      assertTrue(main.isEmpty());
      worker.remove().run();
      assertSame(before, current[0]);
      main.remove().run();
      assertSame(fetched, current[0]);
    }
    assertEquals(2, resets[0]);
    assertEquals(1, notifications[0]);
    assertTrue(MediaCatalogRefresh.shouldEmit(null, changed, true));
    assertTrue(MediaCatalogRefresh.shouldEmit(same, same, false));
  }

  @Test public void failureResetsBusyWithoutReplacingCacheOrReportingSilently() throws Exception {
    Queue<Runnable> worker = new ArrayDeque<>(), main = new ArrayDeque<>();
    MediaProtocol.MediaCatalog cached = catalog("cached");
    MediaProtocol.MediaCatalog[] current = {cached};
    int[] resets = {0}, errors = {0};
    for (boolean silent : new boolean[]{true, false}) {
      MediaCatalogRefresh.fetch(worker::add, main::add, () -> { throw new IOException("offline"); },
          silent, () -> resets[0]++, value -> current[0] = value, error -> errors[0]++);
      worker.remove().run();
      assertSame(cached, current[0]);
      main.remove().run();
      assertSame(cached, current[0]);
      assertEquals(silent ? 0 : 1, errors[0]);
    }
    assertEquals(2, resets[0]);
  }
}
