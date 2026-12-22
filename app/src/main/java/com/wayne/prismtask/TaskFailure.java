package com.wayne.prismtask;

import java.util.regex.*;
import org.json.*;

/** User-facing errors from stable codes and bounded, scrubbed upstream explanations. */
public final class TaskFailure {
  private TaskFailure() {}

  public static String code(String value) {
    String safe = safeCode(value);
    return safe.isEmpty() ? "FAILED" : safe;
  }

  static String safeCode(Object value, String... secrets) {
    if (!(value instanceof String v) || !v.matches("[A-Z0-9_]{1,64}") || v.contains("L" + "20")) return "";
    for (String secret : secrets) if (secret != null && !secret.isEmpty() && v.contains(secret)) return "";
    return v;
  }

  public static String describe(String value, String model, String effort) {
    return withCode(MediaProtocol.describeError(safeCode(value)), safeCode(value));
  }

  static String withCode(String message, String code) {
    if (safeCode(code).isEmpty()) return message;
    String suffix = "（错误码：" + code + "）";
    return message.contains(suffix) ? message : message + suffix;
  }

  static String responseCode(JSONObject response, String... secrets) {
    JSONObject raw = response.optJSONObject("result");
    if (raw == null) raw = new JSONObject();
    JSONObject error = raw.optJSONObject("error"), outer = response.optJSONObject("error");
    for (Object candidate : new Object[]{raw.opt("errorCode"), error == null ? null : error.opt("code"),
        raw.opt("code"), response.opt("errorCode"), outer == null ? null : outer.opt("code"), response.opt("code")}) {
      String code = safeCode(candidate, secrets);
      if (!code.isEmpty()) return code;
    }
    return "";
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
    Matcher host = Pattern.compile("L" + "20", Pattern.CASE_INSENSITIVE).matcher(text);
    if (host.find()) text = text.substring(0, host.start());
    text = text.replaceAll("(?U)\\s+", " ").trim();
    if (text.length() > 300) text = text.substring(0, Character.isHighSurrogate(text.charAt(299)) ? 299 : 300).trim();
    return text;
  }

  static String withDetail(String message, String detail) {
    return detail == null || detail.isBlank() || message.contains(detail) ? message : message + " · 上游说明：" + detail;
  }

  static JSONObject failureResult(JSONObject response, String model, String effort, String... secrets) throws JSONException {
    return failureResultForKind(response, false, secrets);
  }

  static JSONObject failureResultForKind(JSONObject response, boolean extract, String... secrets) throws JSONException {
    JSONObject raw = response.optJSONObject("result");
    if (raw == null) raw = new JSONObject();
    JSONObject error = raw.optJSONObject("error"), outer = response.optJSONObject("error");
    String code = responseCode(response, secrets);
    if (code.isEmpty() && extract) code = "EXTRACT_FAILED";
    String detail = "";
    if (!MediaProtocol.isExtractError(code)) {
      for (JSONObject details : new JSONObject[]{error == null ? null : error.optJSONObject("details"),
          raw.optJSONObject("details"), outer == null ? null : outer.optJSONObject("details"),
          response.optJSONObject("details")}) {
        if (details != null) detail = scrubDetail(details.opt("text"), secrets);
        if (!detail.isEmpty()) break;
      }
    }
    String message = MediaProtocol.describeError(code);
    if (!MediaProtocol.isExtractError(code)) message = withCode(message, code);
    JSONObject result = new JSONObject().put("errorMessage", withDetail(message, detail));
    if (!code.isEmpty()) result.put("errorCode", code);
    if (!detail.isEmpty()) result.put("errorDetail", detail);
    return result;
  }
}
