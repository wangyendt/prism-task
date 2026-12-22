package com.wayne.prismtask;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import org.json.*;

/** HTTPS only, no redirects, no logging of requests/headers/raw errors. */
public final class Api {
  public static final int MAX_IMAGE = 20 * 1024 * 1024, MAX_IMAGES = 50 * 1024 * 1024;

  public static class Failure extends IOException {
    public final int status;
    public final String code;

    public Failure(int status, String message) {
      this(status, message, "");
    }

    public Failure(int status, String message, String code) {
      super(message);
      this.status = status;
      this.code = code;
    }
  }

  @FunctionalInterface
  public interface ProgressListener {
    void onProgress(long done, long total);
  }

  public interface Transport {
    Reply send(URI url, String method, String token, byte[] body, int maxBytes) throws IOException;

    default Reply sendFile(URI url, String token, File body, int maxBytes) throws IOException {
      return send(url, "POST", token, java.nio.file.Files.readAllBytes(body.toPath()), maxBytes);
    }
    default Reply sendFile(URI url, String token, File body, int maxBytes, ProgressListener progress) throws IOException {
      if (progress != null) progress.onProgress(0, body.length());
      Reply reply = sendFile(url, token, body, maxBytes);
      if (progress != null) progress.onProgress(body.length(), body.length());
      return reply;
    }
    default Reply download(URI url, String token, int maxBytes, ProgressListener progress) throws IOException {
      Reply reply = send(url, "GET", token, null, maxBytes);
      if (progress != null && reply.status == 200) progress.onProgress(reply.data.length, reply.data.length);
      return reply;
    }
  }

  public record Reply(int status, byte[] data, String errorCode) {
    public Reply(int status, byte[] data) { this(status, data, ""); }
  }

  private final String base, token;
  private final Transport transport;

  public Api(String base, String token) {
    this(base, token, new HttpsTransport());
  }

  public Api(String base, String token, Transport transport) {
    this.base = Protocol.base(base);
    this.token = token;
    this.transport = transport;
  }

  public Protocol.Catalog models(boolean refresh) throws IOException, JSONException {
    return Protocol.parseCatalog(
        json(
            Protocol.endpoint(base, "v1/models" + (refresh ? "?refresh=true" : "")),
            "GET",
            null,
            200));
  }

  public JSONObject submit(JSONObject body, boolean image) throws IOException, JSONException {
    JSONObject result =
        json(Protocol.endpoint(base, image ? "v1/image" : "v1/text"), "POST", body, 202);
    return submission(result);
  }

  public JSONObject submit(File body, boolean image) throws IOException, JSONException {
    return submit(body, image, null);
  }
  public JSONObject submit(File body, boolean image, ProgressListener progress) throws IOException, JSONException {
    Reply reply =
        transport.sendFile(
            Protocol.endpoint(base, image ? "v1/image" : "v1/text"), token, body, 8 * 1024 * 1024, progress);
    if (reply.status != 202) throw failure(reply, token);
    return submission(new JSONObject(new String(reply.data, StandardCharsets.UTF_8)));
  }

  private JSONObject submission(JSONObject result) throws JSONException {
    String jobId = result.getString("jobId");
    if (!jobId.matches("[A-Za-z0-9_-]{1,100}")) throw new JSONException("Invalid job ID");
    Protocol.serviceLink(base, result.getString("statusUrl"));
    return result;
  }

  public JSONObject poll(String url) throws IOException, JSONException {
    return json(Protocol.serviceLink(base, url), "GET", null, 200);
  }

  JSONObject failureResult(JSONObject response, String model, String effort, String... secrets) throws JSONException {
    String[] all = java.util.Arrays.copyOf(secrets, secrets.length + 1);
    all[secrets.length] = token;
    return TaskFailure.failureResult(response, model, effort, all);
  }

  public void cancel(String url) throws IOException, JSONException {
    json(Protocol.serviceLink(base, url + "/cancel"), "POST", new JSONObject(), 200);
  }

  public byte[] artifact(String url) throws IOException {
    return artifact(url, null);
  }

  public byte[] artifact(String url, ProgressListener progress) throws IOException {
    Reply reply = transport.download(Protocol.serviceLink(base, url), token, MAX_IMAGES, progress);
    if (reply.status != 200) throw failure(reply, token);
    return reply.data;
  }

  private JSONObject json(URI url, String method, JSONObject body, int expected)
      throws IOException, JSONException {
    Reply reply =
        transport.send(
            url,
            method,
            token,
            body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
            8 * 1024 * 1024);
    if (reply.status != expected) throw failure(reply, token);
    return new JSONObject(new String(reply.data, StandardCharsets.UTF_8));
  }

  // Keep in sync with desktop-web/server.py ERRORS.
  static Failure failure(int status, String code) {
    String message = switch (status) {
      case 400 -> "请求参数校验未通过，请检查所选模型、帧数、尺寸、提示词与必填素材";
      case 401 -> "凭证无效或已过期，请前往连接设置更新对应服务的 Token";
      case 403 -> "凭证权限不匹配（请检查媒体、高级视频工坊或语言模型各自对应的凭证）";
      case 404 -> "服务端任务或产物不存在（可能已过期被清理），请重新提交任务";
      case 408 -> "服务请求超时，请缩短内容或减小素材，稍后重新查询";
      case 410 -> "服务端任务或产物已过期，请重新提交任务";
      case 413 -> "上传请求体过大，请压缩/裁剪视频或减少参考图片数量后重试";
      case 422 -> "请求参数校验未通过，请检查所选模型、帧数、尺寸、提示词与必填素材";
      case 429 -> "触发上游频率或额度限制，请稍候再试";
      case 500 -> "服务端内部处理异常，请稍后重试或切换其他模型";
      case 502 -> "网关未收到上游有效响应，请检查服务状态，稍后重新查询或重试";
      case 503 -> "服务端或上游模型服务暂不可用，请稍后重试";
      case 504 -> "网关等待上游响应超时，请缩短任务内容或稍后重新查询，避免重复提交";
      default -> "服务请求失败，请检查连接后重试";
    };
    code = TaskFailure.safeCode(code);
    return new Failure(status, TaskFailure.withCode(MediaProtocol.describeError(code, message)
        + "（HTTP " + status + "）", code), code);
  }

  static Failure failure(Reply reply, String token) {
    String code = TaskFailure.safeCode(reply.errorCode(), token);
    // Custom transports may supply JSON; never reflect its body or diagnostic text.
    if (code.isEmpty() && reply.data().length <= 8192) {
      try { code = TaskFailure.responseCode(new JSONObject(new String(reply.data(), StandardCharsets.UTF_8)), token); }
      catch (JSONException ignored) {}
    }
    return failure(reply.status(), code);
  }

  static String readErrorCode(HttpURLConnection connection, String token) {
    try (InputStream in = connection.getErrorStream()) {
      if (in != null) return TaskFailure.responseCode(
          new JSONObject(new String(readLimited(in, 8192), StandardCharsets.UTF_8)), token);
    } catch (IOException | JSONException ignored) {}
    return "";
  }

  public static byte[] readLimited(InputStream input, int limit) throws IOException {
    return readLimited(input, limit, -1, null);
  }

  static byte[] readLimited(InputStream input, int limit, long total, ProgressListener progress) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (progress != null) progress.onProgress(0, Math.max(0,total));
    byte[] buffer = new byte[64 * 1024];
    int n;
    while ((n = input.read(buffer)) != -1) {
      if (out.size() + n > limit) throw new IOException("内容超过大小限制");
      out.write(buffer, 0, n);
      if (progress != null) progress.onProgress(out.size(), Math.max(0,total));
    }
    if (total >= 0 && out.size() != total) throw new IOException("产物下载不完整");
    return out.toByteArray();
  }

  public static final class HttpsTransport implements Transport {
    @Override
    public Reply send(URI url, String method, String token, byte[] body, int maxBytes)
        throws IOException {
      return exchange(url, method, token, body, null, maxBytes, null, null);
    }

    @Override
    public Reply sendFile(URI url, String token, File body, int maxBytes) throws IOException {
      return sendFile(url, token, body, maxBytes, null);
    }

    @Override
    public Reply sendFile(URI url, String token, File body, int maxBytes, ProgressListener progress) throws IOException {
      return exchange(url, "POST", token, null, body, maxBytes, progress, null);
    }

    @Override
    public Reply download(URI url, String token, int maxBytes, ProgressListener progress) throws IOException {
      return exchange(url, "GET", token, null, null, maxBytes, null, progress);
    }

    private Reply exchange(
        URI url, String method, String token, byte[] body, File file, int maxBytes,
        ProgressListener upload, ProgressListener download)
        throws IOException {
      HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(15000);
      connection.setReadTimeout(file == null && download == null ? 45000 : 180000);
      connection.setRequestMethod(method);
      connection.setRequestProperty("Authorization", "Bearer " + token);
      connection.setRequestProperty("Accept", download == null ? "application/json" : "*/*");
      connection.setRequestProperty("Accept-Encoding", "identity");
      try {
        if (body != null || file != null) {
          connection.setDoOutput(true);
          connection.setRequestProperty("Content-Type", "application/json");
          connection.setFixedLengthStreamingMode(file == null ? body.length : file.length());
          try (OutputStream out = connection.getOutputStream()) {
            if (file == null) out.write(body);
            else
              try (InputStream in = new FileInputStream(file)) {
                MediaApi.copyBounded(in, out, file.length(), file.length(), upload);
              }
          }
        }
        int status = connection.getResponseCode();
        // Only validated codes leave an error response; never reflect its text.
        if (status < 200 || status >= 300) {
          return new Reply(status, new byte[0], readErrorCode(connection, token));
        }
        try (InputStream in = connection.getInputStream()) {
          return new Reply(status, readLimited(in, maxBytes, connection.getContentLengthLong(), download));
        }
      } finally {
        connection.disconnect();
      }
    }

  }
}
