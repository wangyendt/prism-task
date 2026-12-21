package com.wayne.prismtask;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/** All server-supplied links stay within a validated HTTPS service prefix. */
public final class MediaApi {
  public static final long MAX_ARTIFACT = 512L * 1024 * 1024;
  private final String base, token;
  private final Api.Transport transport;
  public MediaApi(String base, String token) { this(base, token, new Api.HttpsTransport()); }
  public MediaApi(String base, String token, Api.Transport transport) {
    this.base = Protocol.base(base);
    this.token = token;
    this.transport = transport;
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
    URI link = Protocol.serviceLink(base, url);
    if (!link.getPath().substring(Protocol.endpoint(base, "v1/jobs/").getPath().length())
        .matches("[A-Za-z0-9_-]{1,100}/artifacts/[0-9]+")) throw new IllegalArgumentException("产物地址无效");
    HttpsURLConnection connection = (HttpsURLConnection) link.toURL().openConnection();
    connection.setInstanceFollowRedirects(false);
    connection.setConnectTimeout(15000);
    connection.setReadTimeout(180000);
    connection.setRequestProperty("Authorization", "Bearer " + credential);
    connection.setRequestProperty("Accept-Encoding", "identity");
    File part = File.createTempFile("artifact-", ".part", dest.getAbsoluteFile().getParentFile());
    try {
      int status = connection.getResponseCode();
      if (status != 200) throw failure(status);
      long expected = connection.getContentLengthLong();
      if (expected > MAX_ARTIFACT) throw new IOException("产物超过大小限制");
      long bytes;
      try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(part)) {
        bytes = copyBounded(in, out, MAX_ARTIFACT, expected, progress);
      }
      if (bytes == 0 || (expected >= 0 && bytes != expected)) throw new IOException("产物下载不完整");
      Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      connection.disconnect();
      Files.deleteIfExists(part.toPath());
    }
  }

  static long copyBounded(InputStream in, OutputStream out, long max) throws IOException {
    return copyBounded(in, out, max, -1, null);
  }
  static long copyBounded(InputStream in, OutputStream out, long max, long total, Api.ProgressListener progress) throws IOException {
    long bytes = 0;
    if (progress != null) progress.onProgress(0, Math.max(0,total));
    byte[] buffer = new byte[64 * 1024];
    int n;
    while ((n = in.read(buffer)) != -1) {
      if (n > max - bytes) throw new IOException("文件超过大小限制");
      out.write(buffer, 0, n);
      bytes += n;
      if (progress != null) progress.onProgress(bytes, Math.max(0,total));
    }
    return bytes;
  }

  private JSONObject json(URI url, String method, String credential, JSONObject body, int expected)
      throws IOException, JSONException {
    return reply(transport.send(url, method, credential,
        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8), 8 * 1024 * 1024), expected);
  }
  private static JSONObject reply(Api.Reply reply, int expected) throws IOException, JSONException {
    if (reply.status() != expected) throw MediaProtocol.isStudioError(reply.errorCode())
        ? new Api.Failure(reply.status(), MediaProtocol.describeError(reply.errorCode())) : failure(reply.status());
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
