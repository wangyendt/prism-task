package com.wayne.prismtask;

import static org.junit.Assert.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

public class MediaApiTest {
  private static final String BASE = "https://example.test/services/media";
  private static final String LINK = "/v1/jobs/example/artifacts/0";
  private static final byte[] DATA = new byte[1_000_000];
  static { new Random(7).nextBytes(DATA); }

  @Rule public TemporaryFolder temporary = new TemporaryFolder();
  private volatile HttpServer server;
  private final List<String> ranges = Collections.synchronizedList(new ArrayList<>());

  private MediaApi client(HttpHandler handler) {
    return new MediaApi(BASE, "", new Api.HttpsTransport(), uri -> {
      assertEquals(Protocol.endpoint(BASE, LINK), uri);
      // A fresh listener per segment lets the handler close the actual TCP
      // connection mid-body, not merely close an incomplete fixed-length stream.
      if (server != null) server.stop(0);
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/services/media" + LINK, exchange -> {
        ranges.add(exchange.getRequestHeaders().getFirst("Range"));
        try { handler.handle(exchange); }
        finally { exchange.close(); }
      });
      server.start();
      URL local = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + uri.getPath()).toURL();
      return (HttpURLConnection) local.openConnection(Proxy.NO_PROXY);
    });
  }

  @After public void stop() {
    if (server != null) server.stop(0);
  }

  private void send(HttpExchange exchange, int start, int stop, boolean partial) throws IOException {
    exchange.getResponseHeaders().set("Connection", "close");
    if (partial) exchange.getResponseHeaders().set("Content-Range",
        "bytes " + start + "-" + (DATA.length - 1) + "/" + DATA.length);
    exchange.sendResponseHeaders(partial ? 206 : 200, DATA.length - start);
    // A fixed-length response closed before its declared size simulates a
    // broken connection rather than an intentionally shorter entity.
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(DATA, start, stop - start);
      out.flush();
      if (stop < DATA.length) server.stop(0);
    } catch (IOException dropped) {
      if (stop == DATA.length) throw dropped;
    }
  }

  @Test(timeout = 20000) public void twoDroppedResponsesResumeExactBytesAndProgress() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    MediaApi api = client(exchange -> {
      int n = requests.getAndIncrement();
      int[] offsets = {0, 350000, 700000, DATA.length};
      send(exchange, offsets[n], offsets[n + 1], n > 0);
    });
    File dest = new File(temporary.getRoot(), "video.mp4");
    List<Long> progress = new ArrayList<>();
    api.downloadArtifact(LINK, "", dest, DATA.length, DATA.length, (done, total) -> {
      assertEquals(DATA.length, total);
      if (!progress.isEmpty()) assertTrue(done >= progress.get(progress.size() - 1));
      progress.add(done);
    });
    assertEquals(Arrays.asList(null, "bytes=350000-", "bytes=700000-"), ranges);
    assertArrayEquals(DATA, Files.readAllBytes(dest.toPath()));
    assertEquals(DATA.length, progress.get(progress.size() - 1).longValue());
    assertFalse(MediaApi.resumePart(dest).exists());
  }

  @Test(timeout = 20000) public void ignoringRangeReplacesPartialRatherThanAppending() throws Exception {
    MediaApi api = client(exchange -> send(exchange, 0, DATA.length, false));
    File dest = new File(temporary.getRoot(), "video.mp4");
    Files.write(MediaApi.resumePart(dest).toPath(), new byte[350000]);
    api.downloadArtifact(LINK, "", dest, DATA.length, DATA.length, null);
    assertEquals(List.of("bytes=350000-"), ranges);
    assertArrayEquals(DATA, Files.readAllBytes(dest.toPath()));
    assertFalse(MediaApi.resumePart(dest).exists());
  }

  @Test(timeout = 20000) public void expiredArtifactsDoNotRetryAndRemovePartial() throws Exception {
    AtomicInteger status = new AtomicInteger(404);
    MediaApi api = client(exchange -> exchange.sendResponseHeaders(status.get(), -1));
    File dest = new File(temporary.getRoot(), "video.mp4");
    for (int code : new int[]{404, 410}) {
      status.set(code);
      ranges.clear();
      Files.write(MediaApi.resumePart(dest).toPath(), new byte[350000]);
      Api.Failure failure = assertThrows(Api.Failure.class,
          () -> api.downloadArtifact(LINK, "", dest, DATA.length, DATA.length, null));
      assertEquals(code, failure.status);
      assertEquals(List.of("bytes=350000-"), ranges);
      assertFalse(MediaApi.resumePart(dest).exists());
      assertFalse(dest.exists());
    }
  }

  @Test(timeout = 20000) public void unsatisfiableRangeRestartsOnce() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    MediaApi api = client(exchange -> {
      if (requests.getAndIncrement() == 0) exchange.sendResponseHeaders(416, -1);
      else send(exchange, 0, DATA.length, false);
    });
    File dest = new File(temporary.getRoot(), "video.mp4");
    Files.write(MediaApi.resumePart(dest).toPath(), new byte[350000]);
    api.downloadArtifact(LINK, "", dest, DATA.length, DATA.length, null);
    assertEquals(Arrays.asList("bytes=350000-", null), ranges);
    assertArrayEquals(DATA, Files.readAllBytes(dest.toPath()));
  }

  @Test(timeout = 20000) public void badRangeAndUntrustedLinkNeverAppend() throws Exception {
    MediaApi api = client(exchange -> {
      exchange.getResponseHeaders().set("Content-Range", "bytes 1-9/10");
      exchange.sendResponseHeaders(206, 9);
      try (OutputStream out = exchange.getResponseBody()) { out.write(new byte[9]); }
    });
    File dest = new File(temporary.getRoot(), "video.mp4");
    byte[] prefix = Arrays.copyOf(DATA, 350000);
    Files.write(MediaApi.resumePart(dest).toPath(), prefix);
    assertThrows(IllegalArgumentException.class, () -> api.downloadArtifact(
        "https://untrusted.example" + LINK, "", dest, DATA.length, DATA.length, null));
    assertTrue(ranges.isEmpty());
    assertThrows(IOException.class, () -> api.downloadArtifact(LINK, "", dest, DATA.length, DATA.length, null));
    assertEquals(List.of("bytes=350000-"), ranges);
    assertArrayEquals(prefix, Files.readAllBytes(MediaApi.resumePart(dest).toPath()));
  }

  @Test(timeout = 30000) public void fiveStallsPreservePartialForManualResume() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    MediaApi api = client(exchange -> {
      int n = requests.getAndIncrement();
      if (n == 0) send(exchange, 0, 350000, false);
      else if (n <= 5) exchange.sendResponseHeaders(503, -1);
      else send(exchange, 350000, DATA.length, true);
    });
    File dest = new File(temporary.getRoot(), "video.mp4");
    assertThrows(Api.Failure.class,
        () -> api.downloadArtifact(LINK, "", dest, DATA.length, DATA.length, null));
    assertEquals(6, requests.get());
    assertArrayEquals(Arrays.copyOf(DATA, 350000), Files.readAllBytes(MediaApi.resumePart(dest).toPath()));
    api.downloadArtifact(LINK, "", dest, DATA.length, DATA.length, null);
    assertEquals(7, requests.get());
    assertEquals("bytes=350000-", ranges.get(6));
    assertArrayEquals(DATA, Files.readAllBytes(dest.toPath()));
    assertFalse(MediaApi.resumePart(dest).exists());
  }
}
