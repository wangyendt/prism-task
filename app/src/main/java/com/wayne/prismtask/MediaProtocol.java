package com.wayne.prismtask;

import java.util.*;
import org.json.*;

/** Wire contract for the media gateway. Raw catalog metadata is not presentation text. */
public final class MediaProtocol {
  private MediaProtocol() {}
  /** Deep copy only replay data, never bearer fields or previous Studio consent. */
  static JSONObject replaySnapshot(JSONObject source, Collection<String> secrets) throws JSONException {
    return (JSONObject) replayValue(source, secrets);
  }

  private static Object replayValue(Object value, Collection<String> secrets) throws JSONException {
    if (value instanceof JSONObject object) {
      JSONObject copy = new JSONObject();
      for (Iterator<String> it = object.keys(); it.hasNext();) {
        String key = it.next();
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (Set.of("token", "authorization", "credential", "credentials", "password", "apikey",
            "secret", "secretkey", "clientsecret", "accesskey", "accesstoken", "refreshtoken", "bearertoken", "codextoken", "mediatoken",
            "studiotoken", "llmtoken", "consent").contains(normalized)) continue;
        copy.put(key, replayValue(object.get(key), secrets));
      }
      return copy;
    }
    if (value instanceof JSONArray array) {
      JSONArray copy = new JSONArray();
      for (int i = 0; i < array.length(); i++) copy.put(replayValue(array.get(i), secrets));
      return copy;
    }
    if (value instanceof String text) {
      for (String secret : secrets)
        if (!secret.isEmpty() && (secret.length() >= 8 || text.equals(secret))) text = text.replace(secret, "••••");
      return text;
    }
    return value;
  }

  public static final long DEFAULT_STUDIO_SECONDS = 300;
  public static final int STUDIO_MAX_FRAMES = 9000;
  public record VideoLimits(long durationMs, int frames, int pixels, int edge) {}

  private static long catalogLimit(MediaCatalog catalog, String name, long fallback) {
    JSONObject limits = catalog == null ? null : catalog.raw().optJSONObject("limits");
    long value = limits == null ? fallback : limits.optLong(name, fallback);
    return value > 0 ? value : fallback;
  }

  public static long maxBodyBytes(MediaCatalog catalog) {
    return Math.min(MediaPayload.MAX_BODY, catalogLimit(catalog, "max_body_bytes", MediaPayload.MAX_BODY));
  }

  /** A null mode denotes ordinary diffusion video; Wan retains its short input budget. */
  public static VideoLimits videoLimits(MediaCatalog catalog, String studioMode) {
    if ("wan_refine".equals(studioMode)) return new VideoLimits(20_000, 480, 2_073_600, 2048);
    if ("swap".equals(studioMode) || "refine".equals(studioMode) || "upscale".equals(studioMode)) {
      long seconds = Math.min(DEFAULT_STUDIO_SECONDS, catalogLimit(catalog, "studio_max_seconds", DEFAULT_STUDIO_SECONDS));
      return new VideoLimits(seconds * 1000, STUDIO_MAX_FRAMES, 2_073_600, 2048);
    }
    return new VideoLimits((250_000 + 23) / 24, 250, 1_250_000, 2048);
  }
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

  public static boolean available(LlmModel model) {
    return model.ready() && model.runnable();
  }

  public static String gpuLabel(LlmModel model) {
    return model.gpusRequired() <= 1 ? "单卡起步 · 多卡自动加速" :
        "至少 " + model.gpusRequired() + " 卡 · 自动多卡并行";
  }

  public static String llmStatusLabel(LlmModel model) {
    return !model.ready() ? "下载中 / 未下载" :
        model.runnable() ? "已就绪" : "可用卡数不足";
  }

  public static String selectLlmModel(LlmCatalog catalog, String selected) {
    if (catalog == null) return "";
    if (catalog.models().stream().anyMatch(m -> m.id().equals(selected) && available(m))) return selected;
    return catalog.models().stream().filter(MediaProtocol::available).map(LlmModel::id).findFirst().orElse("");
  }

  public static String parallelGpuLabel(JSONObject result, JSONObject meta) {
    JSONArray gpus = result == null ? null : result.optJSONArray("gpus");
    if (gpus == null || gpus.length() == 0) gpus = meta == null ? null : meta.optJSONArray("gpus");
    return gpus == null || gpus.length() == 0 ? "" : "并行 " + gpus.length() + " 卡";
  }

  public static boolean terminal(String status) {
    return "completed".equals(status) || "failed".equals(status) || "cancelled".equals(status);
  }

  public static String stageLabel(String stage) {
    return switch (stage == null ? "" : stage) {
      case "准备素材", "上传中", "正在下载结果", "上传失败", "下载失败", "上传中断", "缓存已过期" -> stage;
      case "uploading" -> "上传中";
      case "downloading" -> "正在下载结果";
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
    if ("audio.clone".equals(job.optString("task"))) {
      Object prompt = job.opt("prompt"), transcript = job.opt("prompt_text");
      if (!Boolean.TRUE.equals(job.opt("consent")) || !(prompt instanceof String text) || text.isBlank() || text.length() > 500
          || job.has("prompt_text") && (!(transcript instanceof String t) || t.length() > 1000)
          || job.has("seed") && !(job.opt("seed") instanceof Integer || job.opt("seed") instanceof Long))
        throw new IllegalArgumentException("请检查参考音频、原文、朗读文本及素材授权");
      return envelope("studio", job);
    }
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
    if (!Set.of(512,1024,2048,4096,8192,16384).contains(maxTokens)) throw new IllegalArgumentException("生成长度无效");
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
    if (frames.length == 0 || frames.length > WorkflowProtocol.MAX_DIRECTOR_SHOTS) return false;
    int total = 0;
    for (int n : frames) {
      if (!validH3Frames(n)) return false;
      total += n;
    }
    return total <= WorkflowProtocol.MAX_DIRECTOR_FRAMES;
  }
  public static boolean validDimensions(int width, int height) {
    return width >= 320 && height >= 320 && width <= 1536 && height <= 1536
        && width % 32 == 0 && height % 32 == 0 && (long) width * height <= 1_250_000;
  }

  static boolean isStudioError(String code) {
    return code != null && Set.of("REF_NO_FACE", "REF_MULTIPLE_FACES", "REF_OVERSIZE",
        "VIDEO_NO_FACE", "VIDEO_LIMIT", "OUTPUT_LIMIT").contains(code);
  }

  static final long EXTRACT_LIMIT = 48L * 1024 * 1024;
  static boolean isExtractError(String code) {
    return code != null && Set.of("EXTRACT_CHALLENGE_OR_BLOCKED", "EXTRACT_UNSUPPORTED_URL",
        "EXTRACT_TOO_LARGE", "EXTRACT_TIMEOUT", "EXTRACT_TOOL_MISSING",
        "EXTRACT_RAM_UNAVAILABLE", "EXTRACT_FAILED").contains(code);
  }

  static String extractErrorCode(JSONObject response) {
    JSONObject result = response.optJSONObject("result");
    if (result == null) result = new JSONObject();
    JSONObject error = result.optJSONObject("error"), outer = response.optJSONObject("error");
    for (String code : List.of(result.optString("errorCode"), error == null ? "" : error.optString("code"),
        result.optString("code"), response.optString("errorCode"), outer == null ? "" : outer.optString("code"),
        response.optString("code"))) {
      if (isExtractError(code)) return code;
    }
    return "EXTRACT_FAILED";
  }

  public static String describeError(String code) {
    return switch (code == null ? "" : code.toUpperCase(Locale.ROOT)) {
      case "REF_NO_FACE" -> "参考图未检测到清晰人脸，请更换正面清晰单人照";
      case "REF_MULTIPLE_FACES" -> "参考图检测到多张人脸，请使用单人参考照";
      case "REF_OVERSIZE" -> "参考图分辨率超过 800 万像素上限，请压缩后重试";
      case "VIDEO_NO_FACE" -> "视频中未检测到可用人脸，请检查源视频画面";
      case "VIDEO_LIMIT" -> "视频超过允许的分辨率、帧数或时长限制，请先裁剪压缩";
      case "OUTPUT_LIMIT" -> "成片体积超过网关上限，请缩短时长或关闭超清后重试";
      case "UNAUTHORIZED" -> "凭证无效，请更新连接设置";
      case "WRONG_CREDENTIAL" -> "凭证权限不匹配，请检查媒体或高级视频工坊凭证";
      case "JOB_NOT_FOUND", "ARTIFACT_NOT_FOUND", "NOT_FOUND" -> "任务或产物不存在或已过期";
      case "BODY_TOO_LARGE" -> "视频或上传内容过大，请压缩或减少素材";
      case "JOB_BUFFER_FULL", "BUSY" -> "媒体工坊繁忙，请稍后重试";
      case "INVALID_JOB", "INVALID_KIND", "INVALID_BODY", "INVALID_JSON", "REJECTED" -> "请求参数有误，请检查任务设置和素材";
      case "INVALID_TEXT", "INVALID_URL", "UNSUPPORTED_URL", "NO_URL" -> "分享内容无效，请重新复制视频分享链接";
      case "EXTRACT_CHALLENGE_OR_BLOCKED" -> "抖音限制了无登录自动提取（需要登录或验证），请先在抖音保存视频后直接导入";
      case "EXTRACT_UNSUPPORTED_URL" -> "链接格式不支持，请粘贴公开的抖音视频分享链接";
      case "EXTRACT_TOO_LARGE" -> "该视频超过 48 MiB 提取上限，请先保存到本地裁剪后导入";
      case "EXTRACT_TIMEOUT" -> "视频提取超时，请稍后重试或直接导入本地视频";
      case "EXTRACT_TOOL_MISSING", "EXTRACT_RAM_UNAVAILABLE" -> "服务端视频提取环境暂不可用，请直接导入本地视频";
      case "SERVICE_UNAVAILABLE" -> "媒体工坊暂不可用";
      case "TASK_DISABLED", "DISABLED" -> "当前任务暂不可用";
      case "NOT_READY", "IMAGE_NOT_READY", "STARTUP_TIMEOUT" -> "模型尚未就绪，请稍后重试";
      case "TIMED_OUT", "TIMEOUT" -> "任务处理超时，请缩短素材或稍后重试";
      case "ASSET_ERROR" -> "素材读取失败，请检查文件格式";
      case "SPEECH_UNAVAILABLE" -> "语音服务暂不可用";
      case "SEGMENT_FAILED" -> "分段视频生成失败";
      case "POST_FAILED" -> "后期处理失败";
      case "WORKER_ERROR", "INFERENCE_ERROR" -> "模型推理失败，请稍后重试";
      case "EXTRACT_FAILED" -> "视频提取失败，请检查链接是否有效或直接导入本地视频";
      case "EMPTY" -> "模型未返回有效结果";
      default -> "任务处理失败，请检查素材或稍后重试";
    };
  }
}
