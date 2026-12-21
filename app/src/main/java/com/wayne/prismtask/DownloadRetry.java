package com.wayne.prismtask;

import java.io.IOException;
import java.io.InterruptedIOException;
import javax.net.ssl.SSLHandshakeException;

/** Retry only the individual artifact transfer, never the upstream job submission. */
final class DownloadRetry {
  @FunctionalInterface interface Transfer<T> { T run() throws IOException; }
  @FunctionalInterface interface Backoff { void pause() throws InterruptedException; }

  static boolean expired(Exception error) {
    return error instanceof Api.Failure f && (f.status == 404 || f.status == 410);
  }

  static boolean transientError(IOException error) {
    if (error instanceof Api.Failure f) return f.status == 502 || f.status == 503 || f.status == 504;
    return !(error instanceof MediaApi.LimitExceeded) && !(error instanceof SSLHandshakeException);
  }

  static <T> T run(Transfer<T> transfer) throws IOException {
    return run(transfer, () -> Thread.sleep(1500));
  }

  static <T> T run(Transfer<T> transfer, Backoff backoff) throws IOException {
    for (int attempt = 0; ; attempt++) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("下载已中断");
      try { return transfer.run(); }
      catch (IOException error) {
        if (attempt == 2 || !transientError(error)) throw error;
        try { backoff.pause(); }
        catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException("下载已中断");
        }
      }
    }
  }
}
