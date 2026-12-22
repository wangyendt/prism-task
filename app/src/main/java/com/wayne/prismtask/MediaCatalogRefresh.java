package com.wayne.prismtask;

import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Startup refresh policy and worker/main-thread handoff, independent of Android UI. */
final class MediaCatalogRefresh {
  private MediaCatalogRefresh() {}

  enum Decision { SKIP, UNCONFIGURED, THROTTLED, START }

  static Decision decision(boolean preview, boolean refreshing, boolean configured,
      boolean force, boolean silent, long lastRefresh, long now) {
    if (preview || refreshing) return Decision.SKIP;
    if (!configured) return Decision.UNCONFIGURED;
    if (force && lastRefresh > 0 && now - lastRefresh < 15_000) return Decision.THROTTLED;
    if (!force && silent && lastRefresh > 0 && now - lastRefresh < 60_000) return Decision.SKIP;
    return Decision.START;
  }

  static boolean shouldEmit(MediaProtocol.MediaCatalog previous, MediaProtocol.MediaCatalog fetched, boolean silent) {
    return !silent || previous == null || !previous.raw().toString().equals(fetched.raw().toString());
  }

  static void fetch(Executor worker, Executor main, Callable<MediaProtocol.MediaCatalog> request,
      boolean silent, Runnable reset, Consumer<MediaProtocol.MediaCatalog> success,
      Consumer<Exception> failure) {
    worker.execute(() -> {
      MediaProtocol.MediaCatalog fetched;
      try {
        fetched = request.call();
      } catch (Exception e) {
        main.execute(() -> {
          reset.run();
          if (!silent) failure.accept(e);
        });
        return;
      }
      main.execute(() -> {
        reset.run();
        success.accept(fetched);
      });
    });
  }
}
