package com.wayne.prismtask;

import java.util.regex.*;
import org.json.*;

/** User-facing errors from stable codes and bounded, scrubbed upstream explanations. */
public final class TaskFailure {
  private TaskFailure() {}

  public static String code(String value) {
    return value != null && value.matches("[A-Z0-9_]{1,64}") ? value : "FAILED";
  }

  public static String describe(String value, String model, String effort) {
    String selection = safe(model, "所选模型") + " + " + (effort == null ? "服务默认等级" : safe(effort, "所选等级"));
    return switch (code(value)) {
      case "DIRECT_UNSUPPORTED_MODEL", "DIRECT_UNSUPPORTED_REASONING", "DIRECT_UNSUPPORTED_IMAGE_COMBINATION" ->
          "当前接口不支持 " + selection + " 组合，请选择其他模型或思考等级。不会自动换模型，日后仍可再次尝试。";
      case "DIRECT_UNSUPPORTED_IMAGE_MODEL" -> "当前接口不支持请求的绘图模型，请更换绘图模型或使用上游默认设置。";
      case "DIRECT_RATE_LIMITED" -> "上游请求限流，请稍后再试；这不代表所选组合不支持。";
      case "DIRECT_AUTH_FAILED", "AUTH_NOT_FOUND", "AUTH_INVALID", "AUTH_EXPIRED", "AUTH_REFRESH_FAILED" ->
          "服务器的 Codex 登录已失效或没有访问权限，请更新服务器登录；不代表组合不支持。";
      case "DIRECT_SERVER_ERROR" -> "OpenAI 上游暂时异常，请稍后重试，已保留原选择。";
      case "DIRECT_TRANSPORT_ERROR", "TIMEOUT" -> "连接上游中断或超时，请稍后手动重试；不会自动换模型。";
      case "DIRECT_UPSTREAM_BLOCKED" -> "上游入口拒绝了连接，请检查服务器网络和访问状态；不代表组合不支持。";
      case "DIRECT_REQUEST_REJECTED", "DIRECT_HTTP_ERROR", "USAGE_ERROR" ->
          "服务或上游拒绝了请求参数，请检查图片尺寸、质量及输入内容；未确认是模型组合问题。";
      case "DIRECT_EMPTY_IMAGE" -> "上游生图请求未返回图片（可能触发版权 IP 或内容限制，建议改用「本地图像模型」或去掉版权 IP 原名后重试）";
      case "MODEL_UNAVAILABLE", "UNSUPPORTED_MODEL" -> "所选模型当前不可用，请刷新目录或切换其他模型";
      case "UNSUPPORTED_REASONING_EFFORT" -> "所选模型不支持当前思考等级，请改回服务默认或其他等级";
      case "DIRECT_TIMEOUT", "TIMED_OUT" -> "任务处理超时，请缩短内容或稍后重试";
      case "AUTH_ERROR", "UNAUTHORIZED" -> "凭证无效或已过期，请更新连接设置";
      case "RATE_LIMITED", "BUSY" -> "服务繁忙或触发频率限制，请稍后重试";
      case "CANCELLED" -> "任务已取消，原选择和提示词已保留。";
      default -> "任务失败（" + code(value) + "），原请求已保留，可调整后手动重试。";
    };
  }

  // Keep only human-readable text preceding diagnostic/credential markers.
  private static final Pattern UNSAFE_DETAIL = Pattern.compile(
      "(?:\\b(?:bearer|authorization|(?:access[_ -]?|refresh[_ -]?)token|api[_ -]?key|"
      + "password|credential|secret|cookie|traceback|stack\\s*trace|exception)\\b|"
      + "(?:token|password|secret|key|credential|cookie)\\s*[=:]|"
      + "\\b(?:sk-|eyJ)[A-Za-z0-9_.-]+|[A-Za-z0-9_+=.-]{28,}|"
      + "\\b[A-Za-z][A-Za-z0-9+.-]*://|[A-Za-z]:[\\\\/]|[\\\\/]|"
      + "\\bFile\\s+[\"']|\\bat\\s+[\\w.$<>]+\\s*\\(|\\b\\w+(?:Error|Exception)\\s*:|"
      + "\\b[\\w.-]+\\.(?:py|java|js|ts|go|rs|cpp):?\\d*|"
      + "[{}\\[\\]\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f-\\x9f\\u202a-\\u202e\\u2066-\\u2069])", Pattern.CASE_INSENSITIVE);

  static String scrubDetail(Object value, String... secrets) {
    if (!(value instanceof String text)) return "";
    for (String secret : secrets) if (secret != null && !secret.isEmpty()) text = text.replace(secret, "••••");
    Matcher unsafe = UNSAFE_DETAIL.matcher(text);
    if (unsafe.find()) text = text.substring(0, unsafe.start());
    text = text.replaceAll("(?U)\\s+", " ").trim();
    if (text.length() > 300) text = text.substring(0, Character.isHighSurrogate(text.charAt(299)) ? 299 : 300).trim();
    return text;
  }

  static String withDetail(String message, String detail) {
    return detail == null || detail.isBlank() || message.contains(detail) ? message : message + " · 上游说明：" + detail;
  }

  static JSONObject failureResult(JSONObject response, String model, String effort, String... secrets) throws JSONException {
    JSONObject raw = response.optJSONObject("result");
    if (raw == null) raw = new JSONObject();
    JSONObject error = raw.optJSONObject("error");
    if (error == null) error = new JSONObject();
    String code = "FAILED";
    for (Object candidate : new Object[]{raw.opt("errorCode"), error.opt("code"), raw.opt("code"), response.opt("errorCode")}) {
      if (!(candidate instanceof String v) || !v.matches("[A-Z0-9_]{1,64}")) continue;
      boolean sensitive = false;
      for (String secret : secrets) if (secret != null && !secret.isEmpty() && v.contains(secret)) sensitive = true;
      if (!sensitive) { code = v; break; }
    }
    String detail = "";
    for (JSONObject details : new JSONObject[]{error.optJSONObject("details"), raw.optJSONObject("details")}) {
      if (details != null) detail = scrubDetail(details.opt("text"), secrets);
      if (!detail.isEmpty()) break;
    }
    JSONObject result = new JSONObject().put("errorCode", code).put("errorMessage", withDetail(describe(code, model, effort), detail));
    if (!detail.isEmpty()) result.put("errorDetail", detail);
    return result;
  }

  private static String safe(String value, String fallback) {
    return value != null && value.matches("[A-Za-z0-9._:-]{1,128}") ? value : fallback;
  }
}
