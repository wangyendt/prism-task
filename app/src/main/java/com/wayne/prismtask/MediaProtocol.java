package com.wayne.prismtask;

import java.util.*;
import org.json.*;

/** Wire contract for the media gateway. Raw catalog metadata is not presentation text. */
public final class MediaProtocol {
  private MediaProtocol() {}
  /** Live, public progress metrics only. Reject coercions and diagnostic data. */
  public static JSONObject sanitizeProgress(JSONObject raw) {
    return sanitizeProgress(raw, new String[0]);
  }

  static JSONObject sanitizeProgress(JSONObject raw, String... secrets) {
    if (raw == null) return null;
    JSONObject clean = new JSONObject();
    try {
      for (String key : List.of("percent", "current", "total", "secondsDone", "secondsTotal", "step", "steps", "queuePosition")) {
        double value = progressNumber(raw, key);
        if (Double.isFinite(value) && (!key.equals("percent") || value <= 100)) clean.put(key, value);
      }
      for (String key : List.of("phase", "label", "unit")) {
        String value = TaskFailure.scrubDetail(raw.opt(key), secrets);
        if (!value.isBlank() && !value.contains("<") && !value.contains(">")) clean.put(key, value);
      }
      JSONArray gpus = raw.optJSONArray("gpus");
      if (gpus != null) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (int i = 0; i < gpus.length(); i++) {
          if (gpus.opt(i) instanceof Number n) {
            double value = n.doubleValue();
            if (value >= 0 && value <= Integer.MAX_VALUE && value == Math.floor(value)) ids.add((int)value);
          }
        }
        if (!ids.isEmpty()) clean.put("gpus", new JSONArray(ids));
      }
    } catch (JSONException invalid) {
      return null;
    }
    return clean.length() == 0 ? null : clean;
  }

  static double progressNumber(JSONObject raw, String key) {
    if (raw != null && raw.opt(key) instanceof Number n) {
      double value = n.doubleValue();
      if (Double.isFinite(value) && value >= 0) return value;
    }
    return Double.NaN;
  }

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

  /** Standalone upscale shares Studio's long-video input limits, not diffusion limits. */
  public static VideoLimits videoLimitsForTask(MediaCatalog catalog, String task, String studioMode) {
    return videoLimits(catalog, "video_upscale".equals(task) ? "upscale" :
        "video.studio".equals(task) ? studioMode : null);
  }
  public record H3Lora(String name, String label, double defaultStrength,
      String group, String groupLabel, List<String> recommendedFor, String note) {
    public H3Lora(String name, String label, double defaultStrength) {
      this(name, label, defaultStrength, inferLoraGroup(name), "", List.of(), "");
    }
    public H3Lora {
      if (group == null || !Set.of("general", "ref2va", "i2v").contains(group)) group = inferLoraGroup(name);
      if (groupLabel == null || groupLabel.isBlank()) groupLabel = loraGroupLabel(group);
      recommendedFor = recommendedFor == null ? List.of() : List.copyOf(recommendedFor);
      note = note == null ? "" : note;
    }
  }
  public record LoraSelection(String name, double strength) {}

  public static String inferLoraGroup(String name) {
    String key = name == null ? "" : name.toLowerCase(Locale.ROOT);
    if (key.contains("ref2v")) return "ref2va";
    if (key.contains("i2v") || key.contains("fl2v")) return "i2v";
    return "general";
  }

  public static String loraTaskContext(String task, String profile) {
    if (!supportsH3Loras(task, profile)) return "";
    if ("director".equals(task)) return profile.startsWith("h3md_ref") ? "director" : "fl2va";
    return "reference_video".equals(task) || "motion_transfer".equals(task) ? "ref2va" : "fl2va";
  }

  static boolean referenceLoraContext(String context) {
    return "ref2va".equals(context) || "director".equals(context);
  }

  static List<String> loraGroupOrder(String context) {
    return referenceLoraContext(context) ? List.of("general", "ref2va", "i2v") : List.of("general", "i2v", "ref2va");
  }

  static String loraGroupLabel(String group) {
    return switch (group) {
      case "ref2va" -> "多图 / 导演推荐 (REF2VA)";
      case "i2v" -> "单图 / 首尾帧推荐 (I2V)";
      default -> "通用（全 H3）";
    };
  }

  static String recommendedLoraGroup(String context) {
    return referenceLoraContext(context) ? "ref2va" : "i2v";
  }

  record LoraPreset(String label, List<LoraSelection> selections) {}

  private static String loraStem(String name) {
    String basename = name.replace('\\', '/');
    basename = basename.substring(basename.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
    return basename.endsWith(".safetensors") ? basename.substring(0, basename.length() - ".safetensors".length()) : basename;
  }

  /** Resolve preset stems against the live catalog, preserving exact wire names. */
  static List<LoraPreset> availableLoraPresets(List<H3Lora> catalog, String context) {
    Map<String,String> names = new LinkedHashMap<>();
    for (H3Lora lora : catalog) names.putIfAbsent(loraStem(lora.name()), lora.name());
    String motion = names.get("h3_motion_boosterv2"), realism = names.get("hmnsfw_v4"),
        reference = names.get("mysticxxx_mmh3-v5-ref2va");
    List<LoraPreset> result = new ArrayList<>();
    if (motion != null) {
      result.add(new LoraPreset("动态增强", List.of(new LoraSelection(motion, 0.6))));
      if (realism != null) result.add(new LoraPreset("综合写实", List.of(
          new LoraSelection(motion, 0.5), new LoraSelection(realism, 0.6))));
      if (reference != null && referenceLoraContext(context)) result.add(new LoraPreset("多图/导演推荐", List.of(
          new LoraSelection(motion, 0.5), new LoraSelection(reference, 0.7))));
    }
    return List.copyOf(result);
  }

  static double totalLoraStrength(List<LoraSelection> selected) {
    double total = 0;
    for (LoraSelection lora : selected) total += lora.strength();
    return total;
  }

  static boolean highLoraWeight(List<LoraSelection> selected) {
    // Ignore binary floating-point noise at the exact decimal threshold.
    return selected.size() > 4 || totalLoraStrength(selected) > Math.nextUp(2.5);
  }

  public static boolean supportsH3Loras(String task, String profile) {
    if (task == null || profile == null) return false;
    return switch (task) {
      case "text_to_video", "image_to_video", "first_last", "extend_video" -> Set.of("h3", "h3_eros").contains(profile);
      case "reference_video" -> Set.of("h3", "h3_eros", "depth").contains(profile);
      case "motion_transfer" -> "tara".equals(profile);
      case "director" -> Set.of("h3md", "h3md_ref", "h3md_eros", "h3md_ref_eros").contains(profile);
      default -> false;
    };
  }

  private static boolean validStrength(double strength) {
    return Double.isFinite(strength) && strength >= 0 && strength <= 2;
  }

  public static boolean validH3Loras(List<LoraSelection> loras) {
    if (loras == null || loras.size() > 6) return false;
    Set<String> names = new HashSet<>();
    for (LoraSelection lora : loras)
      if (lora == null || lora.name() == null || lora.name().isBlank() ||
          !names.add(lora.name()) || !validStrength(lora.strength())) return false;
    return true;
  }

  public static JSONArray toLorasJson(List<LoraSelection> loras) throws JSONException {
    if (!validH3Loras(loras)) throw new IllegalArgumentException("H3 LoRA 须为 0–6 个不同名称，权重 0.0–2.0");
    JSONArray result = new JSONArray();
    for (LoraSelection lora : loras)
      result.put(new JSONObject().put("name", lora.name()).put("strength", lora.strength()));
    return result;
  }

  /** Older jobs have no LoRA array. Ignore malformed historical data safely. */
  static List<LoraSelection> parseLoraSelections(JSONArray array) {
    List<LoraSelection> result = new ArrayList<>();
    if (array != null) for (int i = 0; i < array.length(); i++) {
      JSONObject item = array.optJSONObject(i);
      if (item == null || !(item.opt("name") instanceof String name) ||
          !(item.opt("strength") instanceof Number strength)) continue;
      LoraSelection selection = new LoraSelection(name, strength.doubleValue());
      List<LoraSelection> next = new ArrayList<>(result);
      next.add(selection);
      if (validH3Loras(next)) result.add(selection);
    }
    return List.copyOf(result);
  }

  private static List<H3Lora> parseH3Loras(JSONArray array) {
    List<H3Lora> result = new ArrayList<>();
    Set<String> names = new HashSet<>();
    if (array != null) for (int i = 0; i < array.length(); i++) {
      JSONObject item = array.optJSONObject(i);
      if (item == null || !(item.opt("name") instanceof String name) || name.isBlank() ||
          !(item.opt("default_strength") instanceof Number strength) ||
          !validStrength(strength.doubleValue()) || !names.add(name)) continue;
      List<String> recommended = new ArrayList<>();
      JSONArray values = item.optJSONArray("recommended_for");
      if (values != null) for (int j = 0; j < values.length(); j++)
        if (values.opt(j) instanceof String value && !value.isBlank()) recommended.add(value);
      String label = catalogString(item, "label", name);
      result.add(new H3Lora(name, label, strength.doubleValue(), catalogString(item, "group", ""),
          catalogString(item, "group_label", ""), recommended, catalogString(item, "note", "")));
    }
    return List.copyOf(result);
  }

  private static String catalogString(JSONObject item, String key, String fallback) {
    return item.opt(key) instanceof String value && !value.isBlank() ? value : fallback;
  }

  public record MediaCatalog(String version, Map<String, JSONObject> tasks,
      Map<String, Map<String, String>> routes, JSONObject aliases, JSONObject quality,
      JSONObject studio, JSONObject llm, List<String> upscaleModes, boolean extractorReady,
      int multiImageMax, int directorMaxCharacters, JSONObject raw, List<H3Lora> h3Loras) {
    public MediaCatalog(String version, Map<String, JSONObject> tasks,
        Map<String, Map<String, String>> routes, JSONObject aliases, JSONObject quality,
        JSONObject studio, JSONObject llm, List<String> upscaleModes, boolean extractorReady,
        int multiImageMax, int directorMaxCharacters, JSONObject raw) {
      this(version, tasks, routes, aliases, quality, studio, llm, upscaleModes, extractorReady,
          multiImageMax, directorMaxCharacters, raw, List.of());
    }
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
        raw.optInt("director_max_characters", 8), raw, parseH3Loras(raw.optJSONArray("h3_loras")));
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
    for (String field : List.of("upscaleGpus", "gpus")) {
      for (JSONObject source : new JSONObject[]{result, meta}) {
        JSONArray gpus = source == null ? null : source.optJSONArray(field);
        if (gpus != null && gpus.length() > 0) return "并行 " + gpus.length() + " 卡";
      }
    }
    return "";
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
    if (job.has("loras")) {
      JSONArray loras = job.optJSONArray("loras");
      if (!supportsH3Loras(job.optString("capability"), job.optString("profile")) ||
          loras == null || parseLoraSelections(loras).size() != loras.length())
        throw new IllegalArgumentException("H3 LoRA 参数无效");
    }
    JSONObject body = envelope("media", job);
    if (body.getJSONObject("job").optJSONArray("loras") != null &&
        body.getJSONObject("job").getJSONArray("loras").length() == 0) body.getJSONObject("job").remove("loras");
    if (upscale) {
      if (mode == null || !Set.of("restore", "alternate", "fast").contains(mode))
        throw new IllegalArgumentException("请选择画质增强模式");
      body.put("upscale", new JSONObject().put("enabled", true).put("mode", mode));
    }
    return body;
  }

  public static JSONObject studioJob(JSONObject job) throws JSONException {
    if (job.has("loras")) throw new IllegalArgumentException("此任务不支持 H3 LoRA");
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

  /** Fit the source aspect ratio on the same dimension lattice as desktop-web. */
  public static int[] fitDimensions(int srcWidth, int srcHeight, boolean video) {
    if (srcWidth <= 0 || srcHeight <= 0) return null;
    double ratio = (double) srcWidth / srcHeight;
    int target = video ? 400_000 : 1_048_576;
    int[] best = null;
    double bestScore = Double.POSITIVE_INFINITY;
    int bestDelta = Integer.MAX_VALUE;
    for (int w = 320; w <= 1536; w += 32) {
      for (int h = 320; h <= 1536; h += 32) {
        if (!validDimensions(w, h)) continue;
        int area = w * h, delta = Math.abs(area - target);
        double score = Math.abs(Math.log(((double) w / h) / ratio))
            + 0.12 * Math.abs(Math.log((double) area / target));
        if (score < bestScore || (score == bestScore &&
            (delta < bestDelta || (delta == bestDelta && w < best[0])))) {
          best = new int[]{w, h};
          bestScore = score;
          bestDelta = delta;
        }
      }
    }
    return best;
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

  static String extractErrorCode(JSONObject response, String... secrets) {
    String code = TaskFailure.responseCode(response, secrets);
    return code.isEmpty() ? "EXTRACT_FAILED" : code;
  }

  // Keep in sync with desktop-web/server.py ERROR_CATALOG.
  public static String describeError(String code) {
    return describeError(code, "任务处理失败，请检查素材或稍后重试");
  }

  static String describeError(String code, String fallback) {
    return switch (code == null ? "" : code) {
      case "REF_NO_FACE" -> "参考图未检测到清晰人脸，请更换正面清晰单人照";
      case "REF_MULTIPLE_FACES" -> "参考图检测到多张人脸，请使用单人参考照";
      case "REF_OVERSIZE" -> "参考图分辨率超过 800 万像素上限，请压缩后重试";
      case "VIDEO_NO_FACE" -> "视频中未检测到可用人脸，请检查源视频画面";
      case "VIDEO_LIMIT" -> "视频超过允许的分辨率、帧数或时长限制，请先裁剪压缩";
      case "OUTPUT_LIMIT" -> "成片体积超过网关上限，请缩短时长或关闭超清后重试";
      case "EXTRACT_CHALLENGE_OR_BLOCKED" -> "抖音限制了无登录自动提取（需要登录或验证），请先在抖音保存视频后直接导入";
      case "EXTRACT_UNSUPPORTED_URL" -> "链接格式不支持，请粘贴公开的抖音视频分享链接";
      case "EXTRACT_TOO_LARGE" -> "该视频超过 48 MiB 提取上限，请先保存到本地裁剪后导入";
      case "EXTRACT_TIMEOUT" -> "视频提取超时，请稍后重试或直接导入本地视频";
      case "EXTRACT_TOOL_MISSING", "EXTRACT_RAM_UNAVAILABLE" -> "服务端视频提取环境暂不可用，请直接导入本地视频";
      case "EXTRACT_FAILED" -> "视频提取失败，请检查链接是否有效或直接导入本地视频";
      case "EMPTY", "DIRECT_EMPTY_TEXT" -> "模型未返回有效正文（常见原因：开启深度思考后思考过程耗尽了生成长度 max_tokens，或触发安全/格式截断；建议换用 abliterix / 397b 模型、调大生成长度，或关闭深度思考后重试）";
      case "CONTEXT_LENGTH_EXCEEDED", "PROMPT_TOO_LONG", "MAX_TOKENS_EXCEEDED" -> "提示词或上下文超过模型长度上限，请精简内容、减少镜头数或分段生成";
      case "CONTENT_POLICY", "SAFETY_BLOCKED", "MODERATION_BLOCKED" -> "请求内容触发模型安全或内容策略限制，请调整表述或改用本地模型重试";
      case "BUSY" -> "服务端资源繁忙（可能已有其他任务占满 GPU 算力或触发并发/频率限制），请等待当前运行中的任务结束后重试";
      case "JOB_BUFFER_FULL", "QUEUE_FULL" -> "服务端任务队列已满，请等待已有任务完成后再提交";
      case "RATE_LIMITED", "DIRECT_RATE_LIMITED" -> "触发上游频率或额度限制，请稍候再试";
      case "OUT_OF_MEMORY", "OOM", "CUDA_OOM", "GPU_OOM", "INSUFFICIENT_GPUS", "NO_GPU" -> "服务端显存或可用 GPU 卡数不足，请等待其他任务释放显存、降低分辨率/时长或改用更小模型重试";
      case "NOT_READY", "IMAGE_NOT_READY" -> "所选模型尚未就绪（可能正在下载或加载权重），请刷新模型状态或稍后重试";
      case "STARTUP_TIMEOUT" -> "模型启动加载超时（大模型首次冷启动耗时较长），请稍后重试或改选较小模型";
      case "TIMED_OUT", "TIMEOUT", "DIRECT_TIMEOUT" -> "任务处理超时，请缩短视频时长/镜头数、减小输入素材或关闭深度思考后重试";
      case "MODEL_UNAVAILABLE", "UNSUPPORTED_MODEL", "DIRECT_UNSUPPORTED_MODEL" -> "所选模型当前不可用或不受上游支持，请刷新模型目录或切换其他模型";
      case "UNSUPPORTED_REASONING_EFFORT", "DIRECT_UNSUPPORTED_REASONING" -> "所选模型不支持当前思考等级，请改回服务默认或更换其他等级";
      case "DIRECT_UNSUPPORTED_IMAGE_MODEL", "DIRECT_UNSUPPORTED_IMAGE_COMBINATION" -> "当前主模型、思考等级或生图参数组合不受上游支持，请调整组合后重试";
      case "DIRECT_EMPTY_IMAGE" -> "上游生图请求未返回图片（可能触发版权 IP 或内容限制，建议改用「本地图像模型」或去掉版权 IP 原名后重试）";
      case "TASK_DISABLED", "DISABLED" -> "该任务能力当前在服务端已停用，请选择其他功能";
      case "SERVICE_UNAVAILABLE", "UPSTREAM_UNAVAILABLE" -> "服务端或上游模型服务暂不可用，请稍后重试";
      case "UNAUTHORIZED", "AUTH_ERROR" -> "凭证无效或已过期，请前往连接设置更新对应服务的 Token";
      case "WRONG_CREDENTIAL", "FORBIDDEN" -> "凭证权限不匹配（请检查媒体、高级视频工坊或语言模型各自对应的凭证）";
      case "JOB_NOT_FOUND", "ARTIFACT_NOT_FOUND", "NOT_FOUND" -> "服务端任务或产物不存在（可能已过期被清理），请重新提交任务";
      case "BODY_TOO_LARGE" -> "上传请求体过大，请压缩/裁剪视频或减少参考图片数量后重试";
      case "INVALID_JOB", "INVALID_KIND", "INVALID_BODY", "INVALID_JSON", "REJECTED", "BAD_REQUEST", "VALIDATION_ERROR" -> "请求参数校验未通过，请检查所选模型、帧数、尺寸、提示词与必填素材";
      case "INVALID_TEXT", "INVALID_URL", "UNSUPPORTED_URL", "NO_URL" -> "分享链接无效或不受支持，请重新复制公开视频分享链接";
      case "ASSET_ERROR", "INVALID_MEDIA", "DECODE_ERROR" -> "输入素材读取或解码失败，请检查文件是否损坏并转换为标准 JPG/PNG/MP4/WAV 格式";
      case "SPEECH_UNAVAILABLE" -> "语音识别或语音合成服务暂不可用，请稍后重试或切换离线语音";
      case "SEGMENT_FAILED" -> "多镜头分段视频生成失败，请检查分镜帧数/提示词或减少单次镜头数后重试";
      case "POST_FAILED", "UPSCALE_FAILED" -> "视频/图像后期处理或超清增强失败，可尝试关闭自动超清或切换增强模型后重试";
      case "WORKER_ERROR", "INFERENCE_ERROR", "INTERNAL_ERROR" -> "服务端模型推理执行异常，请稍后重试或切换其他模型";
      case "CANCELLED" -> "任务已取消";
      case "DIRECT_AUTH_FAILED", "AUTH_NOT_FOUND", "AUTH_INVALID", "AUTH_EXPIRED", "AUTH_REFRESH_FAILED" -> "服务器的 Codex 登录已失效或没有访问权限，请更新服务器登录；不代表组合不支持。";
      case "DIRECT_SERVER_ERROR" -> "OpenAI 上游暂时异常，请稍后重试，已保留原选择。";
      case "DIRECT_TRANSPORT_ERROR" -> "连接上游中断或超时，请稍后手动重试；不会自动换模型。";
      case "DIRECT_UPSTREAM_BLOCKED" -> "上游入口拒绝了连接，请检查服务器网络和访问状态；不代表组合不支持。";
      case "DIRECT_REQUEST_REJECTED", "DIRECT_HTTP_ERROR", "USAGE_ERROR" -> "服务或上游拒绝了请求参数，请检查图片尺寸、质量及输入内容；未确认是模型组合问题。";
      default -> fallback;
    };
  }

  static final String THINKING_WARNING = "提示：rprmax 模型开启深度思考跑长任务易耗尽生成长度并报 EMPTY，建议关闭深度思考或改用 abliterix / 397b。";

  static boolean showThinkingWarning(String model, boolean thinking) {
    return thinking && model != null && model.toLowerCase(Locale.ROOT).contains("rprmax");
  }
}
