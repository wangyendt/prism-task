package com.wayne.prismtask;

import java.util.*;
import org.json.*;

/** Wire contract for the media gateway. Raw catalog metadata is not presentation text. */
public final class MediaProtocol {
  private MediaProtocol() {}
  public record MediaCatalog(String version, Map<String, JSONObject> tasks,
      Map<String, Map<String, String>> routes, JSONObject aliases, JSONObject quality,
      JSONObject studio, JSONObject llm, List<String> upscaleModes, boolean extractorReady,
      int multiImageMax, int directorMaxCharacters, JSONObject raw) {
    public JSONObject task(String capability, String profile) {
      return tasks.get(routes.getOrDefault(capability, Map.of()).getOrDefault(profile, ""));
    }
  }
  public record LlmModel(String id, String repo, int gpusRequired, boolean ready, boolean runnable) {}
  public record LlmCatalog(List<LlmModel> models, String updatedAt, JSONObject raw) {}

  public static MediaCatalog parseMediaCatalog(JSONObject raw) throws JSONException {
    Map<String, JSONObject> tasks = new LinkedHashMap<>();
    JSONObject entries = raw.getJSONObject("tasks");
    for (Iterator<String> it = entries.keys(); it.hasNext();) {
      String key = it.next();
      tasks.put(key, entries.getJSONObject(key));
    }
    Map<String, Map<String, String>> routes = new LinkedHashMap<>();
    JSONObject routeData = raw.getJSONObject("routes");
    for (Iterator<String> it = routeData.keys(); it.hasNext();) {
      String key = it.next();
      JSONObject profiles = routeData.getJSONObject(key);
      Map<String, String> values = new LinkedHashMap<>();
      for (Iterator<String> p = profiles.keys(); p.hasNext();) {
        String profile = p.next();
        values.put(profile, profiles.getString(profile));
      }
      routes.put(key, Collections.unmodifiableMap(values));
    }
    JSONArray modes = raw.optJSONArray("upscale_modes");
    List<String> upscale = new ArrayList<>();
    if (modes != null) for (int i = 0; i < modes.length(); i++) upscale.add(modes.getString(i));
    return new MediaCatalog(raw.optString("version"), Collections.unmodifiableMap(tasks),
        Collections.unmodifiableMap(routes), object(raw, "aliases"), object(raw, "quality"),
        object(raw, "studio"), object(raw, "llm"), List.copyOf(upscale),
        raw.optBoolean("extractor_ready"), raw.optInt("multi_image_max", 6),
        raw.optInt("director_max_characters", 8), raw);
  }

  private static JSONObject object(JSONObject raw, String key) {
    JSONObject value = raw.optJSONObject(key);
    return value == null ? new JSONObject() : value;
  }

  public static LlmCatalog parseLlmCatalog(JSONObject raw) throws JSONException {
    List<LlmModel> models = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    JSONArray values = raw.getJSONArray("models");
    for (int i = 0; i < values.length(); i++) {
      JSONObject v = values.getJSONObject(i);
      String id = v.getString("id");
      if (id.isBlank() || !ids.add(id)) throw new JSONException("Invalid model ID");
      models.add(new LlmModel(id, v.optString("repo"), v.getInt("gpus_required"),
          v.getBoolean("ready"), v.getBoolean("runnable")));
    }
    return new LlmCatalog(List.copyOf(models), raw.optString("updatedAt"), raw);
  }

  public static boolean terminal(String status) {
    return "completed".equals(status) || "failed".equals(status) || "cancelled".equals(status);
  }

  public static String stageLabel(String stage) {
    return switch (stage == null ? "" : stage) {
      case "queued" -> "等待处理";
      case "running", "generating", "inference", "media", "studio", "llm" -> "正在处理";
      case "extract", "extracting" -> "正在提取视频";
      case "upscaling", "upscale" -> "正在提升画质";
      case "completed", "done" -> "已完成";
      case "failed" -> "处理失败";
      case "cancelled" -> "已取消";
      default -> "处理中";
    };
  }

  private static JSONObject envelope(String kind, JSONObject job) throws JSONException {
    if (job.has("assets")) throw new IllegalArgumentException("请使用文件槽位上传素材");
    return new JSONObject().put("kind", kind).put("job", new JSONObject(job.toString()));
  }

  public static JSONObject mediaJob(JSONObject job, boolean upscale, String mode) throws JSONException {
    JSONObject body = envelope("media", job);
    if (upscale) {
      if (mode == null || !Set.of("restore", "alternate", "fast").contains(mode))
        throw new IllegalArgumentException("请选择画质增强模式");
      body.put("upscale", new JSONObject().put("enabled", true).put("mode", mode));
    }
    return body;
  }

  public static JSONObject studioJob(JSONObject job) throws JSONException {
    if (!"video.studio".equals(job.optString("task")) || !Boolean.TRUE.equals(job.opt("consent"))
        || !Set.of("swap", "refine", "wan_refine", "upscale").contains(job.optString("mode")))
      throw new IllegalArgumentException("请选择高级视频工坊模式，并确认素材授权");
    if ((job.has("upscale") && !(job.opt("upscale") instanceof Boolean))
        || ("upscale".equals(job.optString("mode")) && !job.optBoolean("upscale"))
        || !Set.of("v4", "fast").contains(job.optString("algorithm", "v4"))
        || !Set.of("1a", "1b", "1c").contains(job.optString("variant", "1a")))
      throw new IllegalArgumentException("高级视频工坊参数无效");
    return envelope("studio", job);
  }

  public static JSONObject llmJob(String profile, String prompt, int maxTokens,
      String systemPrompt, boolean thinking) throws JSONException {
    JSONObject job = new JSONObject().put("profile", profile).put("prompt", prompt)
        .put("max_tokens", maxTokens).put("enable_thinking", thinking);
    if (systemPrompt != null) job.put("system_prompt", systemPrompt);
    return envelope("llm", job);
  }

  public static JSONObject extractRequest(String text) throws JSONException {
    if (text == null || text.isBlank()) throw new IllegalArgumentException("请输入分享内容");
    return new JSONObject().put("text", text);
  }

  public static boolean validH3Frames(int frames) {
    return frames >= 39 && frames <= 243 && (frames - 5) % 17 == 0;
  }
  public static boolean validWanFrames(int frames, boolean replacement) {
    return frames >= 41 && frames <= (replacement ? 81 : 177) && (frames - 1) % 4 == 0;
  }
  public static boolean validDirectorFrames(int... frames) {
    if (frames.length == 0 || frames.length > 6) return false;
    int total = 0;
    for (int n : frames) {
      if (!validH3Frames(n)) return false;
      total += n;
    }
    return total <= 500;
  }
  public static boolean validDimensions(int width, int height) {
    return width >= 320 && height >= 320 && width <= 1536 && height <= 1536
        && width % 32 == 0 && height % 32 == 0 && (long) width * height <= 1_250_000;
  }

  public static String describeError(String code) {
    return switch (code == null ? "" : code.toUpperCase(Locale.ROOT)) {
      case "UNAUTHORIZED" -> "凭证无效，请更新连接设置";
      case "WRONG_CREDENTIAL" -> "凭证权限不匹配，请检查媒体或高级视频工坊凭证";
      case "JOB_NOT_FOUND", "ARTIFACT_NOT_FOUND", "NOT_FOUND" -> "任务或产物不存在或已过期";
      case "BODY_TOO_LARGE", "EXTRACT_TOO_LARGE" -> "视频或上传内容过大，请压缩或减少素材";
      case "JOB_BUFFER_FULL", "BUSY" -> "媒体工坊繁忙，请稍后重试";
      case "INVALID_JOB", "INVALID_KIND", "INVALID_BODY", "INVALID_JSON", "REJECTED" -> "请求参数有误，请检查任务设置和素材";
      case "INVALID_TEXT", "INVALID_URL", "UNSUPPORTED_URL", "NO_URL", "EXTRACT_UNSUPPORTED_URL" -> "分享内容无效，请重新复制视频分享链接";
      case "EXTRACT_CHALLENGE_OR_BLOCKED" -> "视频平台限制了提取，请检查分享链接";
      case "EXTRACT_TOOL_MISSING", "EXTRACT_RAM_UNAVAILABLE", "SERVICE_UNAVAILABLE" -> "媒体工坊暂不可用";
      case "TASK_DISABLED", "DISABLED" -> "当前任务暂不可用";
      case "NOT_READY", "IMAGE_NOT_READY", "STARTUP_TIMEOUT" -> "模型尚未就绪，请稍后重试";
      case "TIMED_OUT", "TIMEOUT", "EXTRACT_TIMEOUT" -> "任务处理超时，请缩短素材或稍后重试";
      case "ASSET_ERROR" -> "素材读取失败，请检查文件格式";
      case "SPEECH_UNAVAILABLE" -> "语音服务暂不可用";
      case "SEGMENT_FAILED" -> "分段视频生成失败";
      case "POST_FAILED" -> "后期处理失败";
      case "WORKER_ERROR", "INFERENCE_ERROR" -> "模型推理失败，请稍后重试";
      case "EXTRACT_FAILED" -> "视频提取失败，请检查链接或稍后重试";
      case "EMPTY" -> "模型未返回有效结果";
      default -> "任务处理失败，请检查素材或稍后重试";
    };
  }
}
