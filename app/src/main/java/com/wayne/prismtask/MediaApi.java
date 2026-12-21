package com.wayne.prismtask;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/** All server-supplied links stay within a validated HTTPS service prefix. */
public final class MediaApi {
  public static final long MAX_ARTIFACT = 512L * 1024 * 1024;
  static final class LimitExceeded extends IOException {
    LimitExceeded() { super("产物超过大小限制"); }
  }
  private static final class InvalidRange extends IOException {
    InvalidRange() { super("产物范围无效"); }
  }
  private static final Pattern CONTENT_RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");
  @FunctionalInterface interface Opener { HttpURLConnection open(URI uri) throws IOException; }
  private final String base, token;
  private final Api.Transport transport;
  private final Opener opener;
  public MediaApi(String base, String token) { this(base, token, new Api.HttpsTransport()); }
  public MediaApi(String base, String token, Api.Transport transport) {
    this(base, token, transport, uri -> (HttpsURLConnection) uri.toURL().openConnection());
  }
  MediaApi(String base, String token, Api.Transport transport, Opener opener) {
    this.base = Protocol.base(base);
    this.token = token;
    this.transport = transport;
    this.opener = opener;
  }
  String credential() { return token; }

  public MediaProtocol.MediaCatalog catalog() throws IOException, JSONException {
    return MediaProtocol.parseMediaCatalog(json(Protocol.endpoint(base, "v1/catalog"), "GET", token, null, 200));
  }
  public MediaProtocol.LlmCatalog llmModels() throws IOException, JSONException {
    return MediaProtocol.parseLlmCatalog(json(Protocol.endpoint(base, "v1/llm/models"), "GET", token, null, 200));
  }
  public JSONObject submitJob(File body, String credential) throws IOException, JSONException {
    return submitJob(body, credential, null);
  }
  public JSONObject submitJob(File body, String credential, Api.ProgressListener progress) throws IOException, JSONException {
    if (!body.isFile() || body.length() == 0) throw failure(400);
    if (body.length() > MediaPayload.MAX_BODY) throw failure(413);
    return submission(reply(transport.sendFile(Protocol.endpoint(base, "v1/jobs"), credential, body, 8 * 1024 * 1024, progress), 202));
  }
  public JSONObject submitExtract(String text) throws IOException, JSONException {
    return submission(json(Protocol.endpoint(base, "v1/extract/video"), "POST", token, MediaProtocol.extractRequest(text), 202));
  }
  public JSONObject submitExtract(File body, Api.ProgressListener progress) throws IOException, JSONException {
    return submission(reply(transport.sendFile(Protocol.endpoint(base, "v1/extract/video"), token,
        body, 8 * 1024 * 1024, progress), 202));
  }
  private JSONObject submission(JSONObject response) throws JSONException {
    String id = response.getString("jobId");
    if (!id.matches("[A-Za-z0-9_-]{1,100}") || !jobLink(response.getString("statusUrl")).equals(Protocol.endpoint(base, "v1/jobs/" + id)))
      throw new JSONException("Invalid submission");
    if (!"queued".equals(response.getString("status"))) throw new JSONException("Invalid status");
    return response;
  }

  private URI jobLink(String url) {
    URI link = Protocol.serviceLink(base, url);
    if (!link.getPath().substring(Protocol.endpoint(base, "v1/jobs/").getPath().length()).matches("[A-Za-z0-9_-]{1,100}"))
      throw new IllegalArgumentException("任务地址无效");
    return link;
  }
  public JSONObject poll(String statusUrl, String credential) throws IOException, JSONException {
    return json(jobLink(statusUrl), "GET", credential, null, 200);
  }
  public void cancel(String statusUrl, String credential) throws IOException, JSONException {
    json(URI.create(jobLink(statusUrl) + "/cancel"), "POST", credential, new JSONObject(), 200);
  }
  public void downloadArtifact(String url, String credential, File dest) throws IOException {
    downloadArtifact(url, credential, dest, null);
  }
  public void downloadArtifact(String url, String credential, File dest, Api.ProgressListener progress) throws IOException {
    downloadArtifact(url, credential, dest, MAX_ARTIFACT, progress);
  }
  void downloadArtifact(String url, String credential, File dest, long limit, Api.ProgressListener progress) throws IOException {
    downloadArtifact(url, credential, dest, limit, -1, progress);
  }
  void downloadArtifact(String url, String credential, File dest, long limit, long artifactSize, Api.ProgressListener progress) throws IOException {
    URI link = Protocol.serviceLink(base, url);
    if (!link.getPath().substring(Protocol.endpoint(base, "v1/jobs/").getPath().length())
        .matches("[A-Za-z0-9_-]{1,100}/artifacts/[0-9]+")) throw new IllegalArgumentException("产物地址无效");
    if (artifactSize > limit) throw new LimitExceeded();
    File part = resumePart(dest);
    int stalls = 0;
    boolean resetRange = false;
    for (int attempt = 0; attempt < 24; attempt++) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("下载已中断");
      long offset = part.length();
      if (offset > limit || artifactSize > 0 && offset >= artifactSize) {
        truncate(part);
        offset = 0;
      }
      long previous = offset;
      HttpURLConnection connection = null;
      try {
        if (progress != null) progress.onProgress(offset, Math.max(0, artifactSize));
        connection = opener.open(link);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(180000);
        connection.setRequestProperty("Authorization", "Bearer " + credential);
        connection.setRequestProperty("Accept-Encoding", "identity");
        if (offset > 0) connection.setRequestProperty("Range", "bytes=" + offset + "-");
        int status = connection.getResponseCode();
        if (status != 200 && status != 206) throw failure(status);
        long length = connection.getContentLengthLong();
        long expected = length >= 0 ? length : artifactSize;
        long segmentLimit = limit;
        if (status == 206) {
          String header = connection.getHeaderField("Content-Range");
          Matcher range = CONTENT_RANGE.matcher(header == null ? "" : header);
          if (!range.matches()) throw new InvalidRange();
          long start, end;
          try {
            start = Long.parseLong(range.group(1));
            end = Long.parseLong(range.group(2));
            expected = Long.parseLong(range.group(3));
          } catch (NumberFormatException invalid) { throw new InvalidRange(); }
          if (expected > limit) throw new LimitExceeded();
          if (start != offset || end < start || expected <= end ||
              artifactSize >= 0 && expected != artifactSize ||
              length >= 0 && length != end - start + 1) throw new InvalidRange();
          segmentLimit = end - start + 1;
        } else {
          offset = 0;  // A server without Range support returned the full entity.
          if (expected > limit) throw new LimitExceeded();
          if (length >= 0 && artifactSize >= 0 && length != artifactSize) throw new InvalidRange();
          if (expected >= 0) segmentLimit = expected;
        }
        try (OutputStream out = new FileOutputStream(part, status == 206);
             InputStream in = connection.getInputStream()) {
          copyBounded(in, out, Math.min(limit - offset, segmentLimit), offset, expected, progress);
        }
        long bytes = part.length();
        if (bytes == 0 || expected >= 0 && bytes != expected || artifactSize >= 0 && bytes != artifactSize)
          throw new IOException("产物下载不完整");
      } catch (IOException error) {
        if (DownloadRetry.expired(error)) {
          part.delete();
          throw error;
        }
        if (error instanceof Api.Failure f && f.status == 416 && previous > 0 && !resetRange) {
          truncate(part);
          resetRange = true;
          stalls++;
        } else if (!(error instanceof InvalidRange) && DownloadRetry.transientError(error)
            && !Thread.currentThread().isInterrupted()) {
          stalls = part.length() > previous ? 0 : stalls + 1;
        } else throw error;
        if (attempt == 23 || stalls >= 5) throw error;
        if (connection != null) {
          connection.disconnect();
          connection = null;
        }
        pause(stalls == 0 ? 500 : 1500);
        continue;
      } finally {
        if (connection != null) connection.disconnect();
      }
      Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return;
    }
  }

  static File resumePart(File dest) {
    return new File(dest.getAbsoluteFile().getParentFile(), ".resume-" + dest.getName() + ".part");
  }

  private static void truncate(File part) throws IOException {
    try (RandomAccessFile file = new RandomAccessFile(part, "rw")) { file.setLength(0); }
  }

  private static void pause(long delay) throws InterruptedIOException {
    try { Thread.sleep(delay); }
    catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("下载已中断");
    }
  }

  static long copyBounded(InputStream in, OutputStream out, long max) throws IOException {
    return copyBounded(in, out, max, -1, null);
  }
  static long copyBounded(InputStream in, OutputStream out, long max, long total, Api.ProgressListener progress) throws IOException {
    return copyBounded(in, out, max, 0, total, progress);
  }
  static long copyBounded(InputStream in, OutputStream out, long max, long offset, long total, Api.ProgressListener progress) throws IOException {
    long bytes = 0;
    if (progress != null) progress.onProgress(offset, Math.max(0,total));
    byte[] buffer = new byte[64 * 1024];
    int n;
    while ((n = in.read(buffer)) != -1) {
      if (n > max - bytes) throw new LimitExceeded();
      out.write(buffer, 0, n);
      bytes += n;
      if (progress != null) progress.onProgress(offset + bytes, Math.max(0,total));
    }
    return bytes;
  }

  private JSONObject json(URI url, String method, String credential, JSONObject body, int expected)
      throws IOException, JSONException {
    return reply(transport.send(url, method, credential,
        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8), 8 * 1024 * 1024), expected);
  }
  private static JSONObject reply(Api.Reply reply, int expected) throws IOException, JSONException {
    if (reply.status() != expected) throw MediaProtocol.isStudioError(reply.errorCode()) || MediaProtocol.isExtractError(reply.errorCode())
        ? new Api.Failure(reply.status(), MediaProtocol.describeError(reply.errorCode()), reply.errorCode()) : failure(reply.status());
    return new JSONObject(new String(reply.data(), StandardCharsets.UTF_8));
  }
  private static Api.Failure failure(int status) {
    String code = switch (status) {
      case 401 -> "UNAUTHORIZED";
      case 403 -> "WRONG_CREDENTIAL";
      case 404, 410 -> "JOB_NOT_FOUND";
      case 413 -> "BODY_TOO_LARGE";
      case 429 -> "JOB_BUFFER_FULL";
      case 400, 422 -> "INVALID_JOB";
      case 503 -> "NOT_READY";
      default -> "FAILED";
    };
    return new Api.Failure(status, MediaProtocol.describeError(code));
  }
}
