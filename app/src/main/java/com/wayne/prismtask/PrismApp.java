package com.wayne.prismtask;

import android.app.Application;
import android.content.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class PrismApp extends Application {
  public static final String DEFAULT_BASE = "https://wangye.xin/services/codex-task";
  public static final String DEFAULT_MEDIA_BASE = "https://wangye.xin/services/media";
  public String engine = "codex", mediaBase = DEFAULT_MEDIA_BASE, llmBase = "";
  public boolean keepAllJobs, refreshingMedia, refreshingLlm;
  public MediaProtocol.MediaCatalog mediaCatalog;
  public MediaProtocol.LlmCatalog llmCatalog;
  public CharacterLibrary characterLibrary;
  public VoiceLibrary voiceLibrary;
  boolean voiceLibraryLoading = true;
  boolean characterLibraryLoading = true;
  public LocalAsrEngine localAsr;
  final MediaStudioSection.State mediaDraft = new MediaStudioSection.State();
  final LocalLlmSection.Draft llmDraft = new LocalLlmSection.Draft();
  final WorkflowDrafts workflows = new WorkflowDrafts();
  boolean asrWorking;
  int asrProgress;
  private long lastMediaRefresh, lastLlmRefresh;

  public interface Listener {
    void changed(String event);
  }

  public final List<Listener> listeners = new CopyOnWriteArrayList<>();
  public final List<Job> jobs = new ArrayList<>();
  public final List<InputImage> inputs = new ArrayList<>();
  final ScheduledExecutorService io = Executors.newScheduledThreadPool(3);
  final Handler main = new Handler(Looper.getMainLooper());
  SharedPreferences prefs;
  Vault vault;
  public String base,
      model = "",
      effort,
      prompt = "",
      mode = "text",
      quality = "auto",
      size = "1024x1024";
  public String notice = "", connectionError = "";
  public boolean manual, preview, refreshing, submitting, importing, localCatalog;
  public Protocol.Catalog catalog;
  long lastRefresh;
  volatile Job active;
  private ScheduledFuture<?> polling;
  private int failures;
  private boolean loadingHistory = true;

  public record InputImage(File file, String name, String mime, int bytes) {}

  public static final class Job {
    public String id, base, url, mode, prompt, model, effort, status, message = "";
    public String engine = "codex", kind = "", stage = "", upscaleModel = "", credentialSlot = "";
    public String task = "";
    public boolean upscaled;
    /** The workflow tag is for history; transport still determines wire and credential handling. */
    public boolean usesCodex() { return "codex".equals(engine) || "workflow".equals(engine) && "codex".equals(kind); }
    public boolean usesLlm() { return "llm".equals(engine) || "workflow".equals(engine) && "llm".equals(kind); }
    public JSONObject mediaMeta = new JSONObject();
    public long created, statusSince, finished;
    public long transferBytes, transferTotal;
    public volatile JSONObject retrySpec;
    public boolean tracking = true;
    public JSONObject result = new JSONObject();
    public List<File> files = new ArrayList<>();
    public List<File> references = new CopyOnWriteArrayList<>();
    public List<File> draftReferences = new CopyOnWriteArrayList<>();

    public String title() {
      return prompt.length() > 70 ? prompt.substring(0, 70) + "…" : prompt;
    }

    /** MIME of a persisted artifact, independent of current engine selection. */
    public String artifactMime(File file) {
      JSONArray artifacts = result.optJSONArray("artifacts");
      if (artifacts != null) for (int i = 0; i < artifacts.length(); i++) {
        JSONObject item = artifacts.optJSONObject(i);
        if (item == null) continue;
        int index = usesCodex() ? i : item.optInt("index", -1);
        String mime = item.optString("mime", item.optString("mimeType", ""));
        if (index >= 0 && mime.matches("(image|audio|video)/[a-zA-Z0-9.+-]+")
            && file.getName().matches(".*-" + index + "\\.[a-zA-Z0-9]+")) return mime;
      }
      return MediaProcessor.normalizeMime(null, file.getName());
    }

    public String artifactKind(File file) {
      String mime = artifactMime(file);
      return mime.substring(0, mime.indexOf('/'));
    }

    JSONObject json() throws JSONException {
      JSONArray paths = new JSONArray();
      for (File f : files) paths.put(f.getName());
      JSONArray refs = new JSONArray();
      for (File f : references) refs.put(f.getName());
      JSONArray drafts = new JSONArray();
      for (File f : draftReferences) drafts.put(f.getName());
      return new JSONObject()
          .put("id", id)
          .put("base", base)
          .put("url", url)
          .put("mode", mode)
          .put("prompt", prompt)
          .put("model", model)
          .put("effort", effort == null ? JSONObject.NULL : effort)
          .put("status", status)
          .put("engine", engine)
          .put("kind", kind)
          .put("task", task)
          .put("stage", stage)
          .put("credentialSlot", credentialSlot)
          .put("upscaled", upscaled)
          .put("upscaleModel", upscaleModel)
          .put("mediaMeta", mediaMeta)
          .put("tracking", tracking)
          .put("created", created)
          .put("statusSince", statusSince)
          .put("finished", finished)
          .put("retrySpec", retrySpec)
          .put("result", result)
          .put("files", paths)
          .put("references", refs)
          .put("draftReferences", drafts)
          .put("message", message);
    }

    static Job parse(JSONObject j, File dir) throws JSONException {
      Job x = new Job();
      x.id = j.getString("id");
      if (!x.id.matches("[A-Za-z0-9_-]{1,100}")) throw new JSONException("Invalid job ID");
      x.base = j.getString("base");
      x.url = j.getString("url");
      x.mode = j.getString("mode");
      x.prompt = j.getString("prompt");
      x.model = j.getString("model");
      x.effort = Protocol.nullable(j, "effort");
      x.status = j.getString("status");
      x.engine = j.optString("engine", "codex");
      x.kind = j.optString("kind", "");
      x.task = j.optString("task", "");
      x.stage = j.optString("stage", "");
      if ("uploading".equals(x.status)) {
        x.status = "failed"; x.stage = "上传中断";
        x.finished = System.currentTimeMillis();
      } else if ("downloading".equals(x.status)) {
        x.status = "running"; x.stage = "等待恢复下载";
      }
      x.credentialSlot = j.optString("credentialSlot", "");
      x.upscaled = j.optBoolean("upscaled");
      x.upscaleModel = j.optString("upscaleModel", "");
      if (j.optJSONObject("mediaMeta") != null) x.mediaMeta = j.optJSONObject("mediaMeta");
      x.created = j.getLong("created");
      x.statusSince = j.optLong("statusSince", x.created);
      if (x.finished == 0) x.finished = j.optLong("finished");
      x.retrySpec = j.optJSONObject("retrySpec");
      x.tracking = j.optBoolean("tracking", true);
      x.result = j.optJSONObject("result");
      if (x.result == null) x.result = new JSONObject();
      x.message = "上传中断".equals(x.stage) ? "上传已中断，请重试" : j.optString("message", "");
      JSONArray paths = j.optJSONArray("files");
      if (paths != null)
        for (int i = 0; i < paths.length(); i++) {
          String name = paths.getString(i);
          if (!name.matches("[A-Za-z0-9_.-]+")) continue;
          File f = new File(dir, name);
          if (f.isFile()) x.files.add(f);
        }
      JSONArray refs = j.optJSONArray("references");
      if (refs != null)
        for (int i = 0; i < refs.length(); i++) {
          String name = refs.getString(i);
          if (!name.matches("[A-Za-z0-9_.-]+")) continue;
          File f = new File(dir, name);
          if (f.isFile()) x.references.add(f);
        }
      JSONArray drafts = j.optJSONArray("draftReferences");
      if (drafts != null) for (int i = 0; i < drafts.length(); i++) {
        String name = drafts.optString(i);
        if (!name.matches("reference-[A-Za-z0-9_.-]+")) continue;
        File f = new File(dir, name);
        if (f.isFile() && !Files.isSymbolicLink(f.toPath())) x.draftReferences.add(f);
      }
      return x;
    }
  }

  @Override
  public void onCreate() {
    super.onCreate();
    final long startedAt = System.currentTimeMillis();
    prefs = getSharedPreferences("prism", MODE_PRIVATE);
    vault = new Vault(this);
    base = prefs.getString("base", DEFAULT_BASE);
    engine = prefs.getString("engine", "codex");
    mediaBase = prefs.getString("mediaBase", DEFAULT_MEDIA_BASE);
    llmBase = prefs.getString("llmBase", "");
    keepAllJobs = prefs.getBoolean("keepAllJobs", false);
    localAsr = new LocalAsrEngine(this, () -> {
      MediaApi client = mediaClient(mediaBase, "media");
      return new LocalAsrEngine.Remote(client, getCacheDir());
    });
    localAsr.setRemoteAllowed(prefs.getBoolean("remoteAsr", false));
    asrProgress = localAsr.isModelDownloaded() ? 100 : 0;
    io.execute(() -> {
      CharacterLibrary library = null;
      try { library = new CharacterLibrary(getFilesDir()); }
      catch (IOException | JSONException ignored) { /* Keep the existing data untouched. */ }
      CharacterLibrary loaded = library;
      VoiceLibrary voice = null;
      try { voice = new VoiceLibrary(getFilesDir()); }
      catch (IOException | JSONException | IllegalArgumentException ignored) { /* Preserve damaged index. */ }
      VoiceLibrary loadedVoices = voice;
      main.post(() -> {
        characterLibrary = loaded;
        voiceLibrary = loadedVoices; voiceLibraryLoading = false;
        emit("voices");
        characterLibraryLoading = false;
        emit("workflow");
      });
    });
    loadMediaCatalogs();
    loadSelection();
    loadCatalog();
    io.execute(
        () -> {
          List<Job> restored = new ArrayList<>();
          try {
            File file = new File(getFilesDir(), "jobs.json");
            if (file.isFile()) {
              JSONArray list =
                  new JSONArray(
                      new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
              for (int i = 0; i < list.length(); i++)
                restored.add(Job.parse(list.getJSONObject(i), artifactDir()));
            }
          } catch (Exception ignored) {
          }
          main.post(
              () -> {
                jobs.addAll(restored);
                loadingHistory = false;
                emit("job");
                if (active == null && !submitting) for (Job j : jobs)
                  if (j.tracking && connected(j) && !terminal(j)) {
                    active = j;
                    resume(j);
                    break;
                  }
              });
        });
    // Input drafts are deliberately ephemeral. Remove abandoned private upload files after process
    // restart.
    io.execute(
        () -> {
          File[] abandoned =
              getCacheDir()
                  .listFiles((dir, name) -> (name.startsWith("request-") && name.endsWith(".json")) || name.startsWith("prepared-"));
          if (abandoned != null) for (File f : abandoned) if (f.lastModified() < startedAt) f.delete();
          File[] parts = getCacheDir().listFiles((dir, name) -> name.startsWith("media-payload-") && name.endsWith(".part"));
          if (parts != null) for (File f : parts) if (f.lastModified() < startedAt) f.delete();
          File[] workflowTemps = getCacheDir().listFiles((dir, name) -> name.startsWith("director-") ||
              name.startsWith("workflow-upscale-"));
          if (workflowTemps != null) for (File f : workflowTemps) if (f.lastModified() < startedAt) f.delete();
          File[] artifactParts = artifactDir().listFiles((dir, name) -> (name.startsWith("artifact-") || name.startsWith("reference-")) && name.endsWith(".part"));
          if (artifactParts != null) for (File f : artifactParts) if (f.lastModified() < startedAt) f.delete();
          File dir = new File(getCacheDir(), "inputs");
          File[] old = dir.listFiles();
          if (old != null) for (File f : old) if (f.lastModified() < startedAt) f.delete();
        });
  }

  void emit(String event) {
    for (Listener listener : listeners) listener.changed(event);
  }

  private String key() {
    try {
      byte[] hash =
          MessageDigest.getInstance("SHA-256").digest(base.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder();
      for (byte b : hash) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
      return hex.substring(0, 20);
    } catch (Exception e) {
      return Integer.toHexString(base.hashCode());
    }
  }

  void loadSelection() {
    model = prefs.getString("model_" + key(), "");
    effort = prefs.getString("effort_" + key() + "_" + model, null);
    manual = prefs.getBoolean("manual_" + key(), false);
  }

  void loadCatalog() {
    catalog = null;
    localCatalog = false;
    try {
      String raw = prefs.getString("catalog_" + key(), "");
      if (!raw.isBlank()) {
        catalog = Protocol.parseCatalog(new JSONObject(raw));
        localCatalog = true;
      }
    } catch (Exception ignored) {
    }
  }

  public void select(String id, boolean byHand) {
    model = id;
    manual = byHand;
    String savedKey = "effort_" + key() + "_" + model;
    Protocol.Model m = catalog == null ? null : catalog.find(id);
    effort =
        prefs.contains(savedKey)
            ? prefs.getString(savedKey, null)
            : (m == null ? null : m.defaultLevel());
    remember();
    emit("selection");
  }

  public void chooseEffort(String selected) {
    effort = selected;
    remember();
    emit("selection");
  }

  private void remember() {
    if (preview) return;
    SharedPreferences.Editor editor =
        prefs.edit().putString("model_" + key(), model).putBoolean("manual_" + key(), manual);
    // A separate marker preserves an explicitly selected service default (null) across model
    // switches.
    editor.putString("effort_" + key() + "_" + model, effort == null ? "" : effort).apply();
  }

  public String selectedEffort() {
    return effort == null || effort.isEmpty() ? null : effort;
  }

  public String selectionError() {
    return mode.equals("image") ? Protocol.imageSelectionError(model)
        : Protocol.selectionError(catalog, model, selectedEffort(), manual);
  }

  public boolean hasToken() {
    try {
      return !vault.read().isBlank();
    } catch (Exception e) {
      connectionError = "安全存储读取失败，请重新填写 Token";
      return false;
    }
  }

  synchronized Api api(String endpoint) throws Exception {
    if (!endpoint.equals(base)) throw new Api.Failure(400, "服务连接已切换，请返回原服务后重新查询");
    String token = vault.read();
    if (token.isBlank()) throw new Api.Failure(401, "请先在连接设置中填写设备 Token");
    return new Api(endpoint, token);
  }

  public synchronized boolean configure(String endpoint, String token) {
    if (submitting || workflowCompleting() || refreshing) {
      error("请先等待当前提交或目录查询结束");
      return false;
    }
    try {
      String normalized = Protocol.base(endpoint);
      if (active != null && !Protocol.terminal(active.status) && !normalized.equals(base)) {
        error("有正在跟踪的任务，请先等待完成或取消后再切换服务");
        return false;
      }
      if (!normalized.equals(base) && token == null) {
        error("切换服务时请重新输入 Token，避免将凭证发送到其它服务");
        return false;
      }
      if (token != null) {
        if (token.chars().anyMatch(Character::isWhitespace) || token.length() > 4096) {
          error("Token 中含空白字符或长度异常");
          return false;
        }
        vault.write(token);
      }
      base = normalized;
      prefs.edit().putString("base", base).apply();
      preview = false;
      loadSelection();
      loadCatalog();
      connectionError = "";
      notice = "连接已保存";
      lastRefresh = 0;
      emit("settings");
      refresh(false);
      return true;
    } catch (IllegalArgumentException e) {
      error(e.getMessage());
      return false;
    } catch (Exception e) {
      error("安全存储写入失败，Token 未保存，请重试");
      return false;
    }
  }

  public void refresh(boolean force) {
    if (preview || refreshing) return;
    if (force && System.currentTimeMillis() - lastRefresh < 15000) {
      error("手动刷新间隔至少 15 秒，稍后再试");
      return;
    }
    if (!hasToken()) {
      connectionError = "填写 Token 后可拉取实时模型目录";
      emit("catalog");
      return;
    }
    String endpoint = base;
    refreshing = true;
    connectionError = "";
    if (force) lastRefresh = System.currentTimeMillis();
    emit("catalog");
    io.execute(
        () -> {
          try {
            Protocol.Catalog fetched = api(endpoint).models(force);
            main.post(
                () -> {
                  if (!base.equals(endpoint) || preview) return;
                  catalog = fetched;
                  localCatalog = false;
                  refreshing = false;
                  prefs.edit().putString("catalog_" + key(), fetched.raw().toString()).apply();
                  // Never silently replace a previously saved selection.
                  if (model.isBlank()) {
                    Protocol.Model m = fetched.models().get(0);
                    model = m.id();
                    effort = m.defaultLevel();
                    manual = false;
                    remember();
                  }
                  notice = fetched.stale() ? "实时刷新失败，服务返回旧目录" : "模型目录已更新";
                  emit("catalog");
                });
          } catch (Exception e) {
            String message = friendly(e);
            main.post(
                () -> {
                  if (!base.equals(endpoint) || preview) return;
                  refreshing = false;
                  localCatalog = catalog != null;
                  connectionError = message;
                  emit("catalog");
                });
          }
        });
  }

  public void submit() {
    if (loadingHistory || submitting || workflowCompleting() || active != null && !terminal(active)) {
      error("已有任务在运行，请先等待完成或取消");
      return;
    }
    if (preview) {
      error("当前为界面预览，退出预览并连接服务后可提交真实任务");
      return;
    }
    String invalid = selectionError();
    if (invalid != null) {
      error(invalid);
      return;
    }
    if (prompt.isBlank()) {
      error("写一点你希望模型完成的内容");
      return;
    }
    if (prompt.length() > 100000) {
      error("提示词过长，请缩短至 10 万字符以内");
      return;
    }
    if (mode.equals("vision") && inputs.isEmpty()) {
      error("识图需要至少一张参考图片");
      return;
    }
    Protocol.Model chosen = catalog == null ? null : catalog.find(model);
    if (!inputs.isEmpty() && chosen != null && !chosen.modalities().contains("image")) {
      error("该模型未声明图片输入能力，请选择支持 image 的模型");
      return;
    }
    if (!hasToken()) {
      error("请在连接设置中填写设备 Token");
      return;
    }
    Job job = new Job();
    job.base = base;
    job.mode = mode;
    job.prompt = prompt.trim();
    job.model = model;
    job.effort = selectedEffort();
    job.created = System.currentTimeMillis();
    job.status = "submitting";
    List<InputImage> images = List.copyOf(inputs);
    String imageSize = size, imageQuality = quality;
    submitCodex(job, images, imageSize, imageQuality, null);
  }

  private void submitCodex(Job job, List<InputImage> images, String imageSize, String imageQuality,
      ExtractCallback callback) {
    submitCodex(job, images, imageSize, imageQuality, callback, null);
  }
  private void submitCodex(Job job, List<InputImage> images, String imageSize, String imageQuality,
      ExtractCallback callback, WorkflowHistory.Snapshot workflow) {
    beginUpload(job);
    io.execute(
        () -> {
          boolean sent = false;
          File payload = new File(getCacheDir(), "request-" + UUID.randomUUID() + ".json");
          try {
            Api client = api(job.base);
            JSONObject body =
                Protocol.request(
                    job.prompt,
                    job.model,
                    job.effort,
                    null,
                    job.mode.equals("image"),
                    imageSize,
                    imageQuality);
            List<Payload.Image> uploads = new ArrayList<>();
            JSONArray refs = new JSONArray();
            for (InputImage image : images) {
              File copy = saveReference(job, image.file(), image.mime());
              uploads.add(new Payload.Image(copy, image.name(), image.mime()));
              refs.put(new JSONObject().put("filename", copy.getName()).put("name", image.name())
                  .put("mime", image.mime()));
            }
            JSONObject retry = new JSONObject().put("type", "codex")
                .put("mode", job.mode).put("prompt", job.prompt).put("model", job.model)
                .put("effort", job.effort).put("size", imageSize).put("quality", imageQuality)
                .put("references", refs);
            saveWorkflowDraft(job, retry, workflow);
            job.retrySpec = MediaProtocol.replaySnapshot(retry, currentSecrets());
            Payload.write(payload, body, uploads);
            main.post(this::persist);
            sent = true;
            JSONObject response = client.submit(payload, job.mode.equals("image"), transferListener(job, "uploading"));
            String id = response.getString("jobId"), url = response.getString("statusUrl");
            main.post(
                () -> {
                  submitting = false;
                  accepted(job, id, url);
                  if (callback != null) extracts.put(job, callback);
                  trimJobs();
                  persist();
                  emit("job");
                  failures = 0;
                  schedule(job, 1);
                });
          } catch (Exception e) {
            boolean uncertain = sent && !(e instanceof Api.Failure);
            String message =
                uncertain
                    ? "提交响应未收到，服务可能已创建任务。为避免重复计费，请先检查服务，再手动提交。"
                    : !sent && e instanceof IOException && !(e instanceof Api.Failure)
                        ? "参考图片或本机临时文件准备失败，请检查图片与可用空间。"
                        : friendly(e);
            main.post(
                () -> {
                  failUpload(job, message);
                  if (callback != null) callback.finished(null, message);
                });
          } finally {
            payload.delete();
          }
        });
  }

  private Collection<String> currentSecrets() {
    List<String> secrets = new ArrayList<>();
    for (String slot : List.of("codex", "media", "studio", "llm"))
      try { secrets.add(vault.read(slot)); } catch (Exception ignored) {}
    return secrets;
  }

  private void beginUpload(Job job) {
    job.id = UUID.randomUUID().toString();
    job.url = "";
    updateStatus(job, "uploading");
    job.stage = "准备素材";
    submitting = true;
    active = job;
    jobs.add(0, job);
    notice = "正在准备素材";
    trimJobs();
    persist();
    emit("job");
  }

  private void accepted(Job job, String id, String url) {
    job.id = id; job.url = url;
    job.stage = "queued";
    job.transferBytes = job.transferTotal = 0;
    updateStatus(job, "queued");
  }

  private void failUpload(Job job, String message) {
    submitting = false;
    if (active == job) active = null;
    updateStatus(job, "failed");
    job.stage = "上传失败";
    job.message = message;
    persist(); emit("job");
  }

  private Api.ProgressListener transferListener(Job job, String status) {
    return new Api.ProgressListener() {
      long last;
      @Override public void onProgress(long done, long total) {
        long now = SystemClock.elapsedRealtime();
        if (done != 0 && done != total && now - last < 150) return;
        last = now;
        main.post(() -> {
          if (!status.equals(job.status)) return;
          job.transferBytes = done;
          job.transferTotal = total;
          job.stage = status.equals("uploading") ? "上传中" : "正在下载结果";
          emit("progress");
        });
      }
    };
  }

  private static boolean transferring(Job job) {
    return "uploading".equals(job.status) || "downloading".equals(job.status);
  }

  private static void updateStatus(Job job, String status) {
    long now = System.currentTimeMillis();
    if (!status.equals(job.status)) job.statusSince = now;
    job.status = status;
    if (Protocol.terminal(status) && job.finished == 0) job.finished = now;
  }

  private File saveReference(Job job, File source, String mime) throws IOException {
    return saveReference(job.references, source, mime);
  }
  private File saveReference(List<File> target, File source, String mime) throws IOException {
    File copy = new File(artifactDir(), "reference-" + UUID.randomUUID() + extension(mime));
    File temp = new File(artifactDir(), copy.getName() + ".part");
    try {
      Files.copy(source.toPath(), temp.toPath());
      Files.move(temp.toPath(), copy.toPath(), StandardCopyOption.ATOMIC_MOVE);
      target.add(copy);
      return copy;
    } finally { temp.delete(); }
  }

  private void saveWorkflowDraft(Job job, JSONObject retry, WorkflowHistory.Snapshot workflow) throws IOException, JSONException {
    if (workflow == null) return;
    retry.put("workflowDraft", workflow.draft());
    JSONObject refs = new JSONObject();
    for (var entry : workflow.files().entrySet()) {
      MediaPayload.Slot slot = entry.getValue();
      if (!Set.of("image/jpeg", "image/png", "image/webp", "image/gif").contains(slot.mime()) ||
          !slot.file().isFile() || slot.file().length() <= 0 || slot.file().length() > Api.MAX_IMAGE)
        throw new IOException("角色参考图格式或大小无效");
      File copy = saveReference(job.draftReferences, slot.file(), slot.mime());
      refs.put(entry.getKey(), new JSONObject().put("filename", copy.getName()).put("mime", slot.mime()));
    }
    retry.put("draftReferences", refs);
  }

  private WorkflowHistory.Snapshot retryWorkflow(Job old) {
    JSONObject draft = old.retrySpec.optJSONObject("workflowDraft");
    if (draft == null) return null;
    Map<String, MediaPayload.Slot> files = new LinkedHashMap<>();
    JSONObject refs = old.retrySpec.optJSONObject("draftReferences");
    if (refs != null) for (Iterator<String> it = refs.keys(); it.hasNext();) {
      String key = it.next();
      JSONObject ref = refs.optJSONObject(key);
      if (ref == null) continue;
      File file = WorkflowHistory.saved(ref, old.draftReferences, artifactDir());
      if (file != null) files.put(key, new MediaPayload.Slot(file, ref.optString("mime")));
    }
    return new WorkflowHistory.Snapshot(draft, files);
  }

  private File retryFile(Job job, JSONObject ref) throws JSONException {
    return retryFile(job, ref, artifactDir());
  }

  private static File retryFile(Job job, JSONObject ref, File directory) throws JSONException {
    String name = ref.getString("filename");
    if (!name.matches("reference-[A-Za-z0-9_.-]+")) throw new JSONException("Invalid reference");
    File file = new File(directory, name);
    if (!job.references.contains(file) || !file.isFile() || Files.isSymbolicLink(file.toPath()))
      throw new JSONException("Missing reference");
    return file;
  }

  public boolean canRetry(Job job) {
    return canRetry(job, artifactDir());
  }

  static boolean canRetry(Job job, File directory) {
    if (!Set.of("failed", "cancelled").contains(job.status) || job.retrySpec == null) return false;
    try {
      JSONObject spec = job.retrySpec;
      Set<File> saved = new HashSet<>();
      switch (spec.getString("type")) {
        case "codex" -> {
          JSONArray refs = spec.getJSONArray("references");
          for (int i = 0; i < refs.length(); i++) saved.add(retryFile(job, refs.getJSONObject(i), directory));
        }
        case "media" -> {
          JSONObject slots = spec.getJSONObject("fileSlots");
          for (Iterator<String> it = slots.keys(); it.hasNext();) saved.add(retryFile(job, slots.getJSONObject(it.next()), directory));
          spec.getJSONObject("body");
        }
        case "extract" -> spec.getString("text");
        default -> { return false; }
      }
      return saved.equals(new HashSet<>(job.references));
    } catch (JSONException e) { return false; }
  }

  /** Copy, rather than attach the history files themselves: removing a composer
   * attachment must never delete the saved reference needed for another retry. */
  static List<InputImage> copyRetryImages(Job job, File directory, File inputDir) {
    List<InputImage> restored = new ArrayList<>();
    if (!inputDir.isDirectory() && !inputDir.mkdirs()) return restored;
    Map<String, JSONObject> metadata = new HashMap<>();
    JSONArray refs = job.retrySpec == null ? null : job.retrySpec.optJSONArray("references");
    if (refs != null) for (int i = 0; i < refs.length(); i++) {
      JSONObject ref = refs.optJSONObject(i);
      if (ref != null) metadata.put(ref.optString("filename"), ref);
    }
    for (File file : job.references) {
      File target = null;
      try {
        if (!file.getName().matches("reference-[A-Za-z0-9_.-]+") ||
            !file.getParentFile().getCanonicalFile().equals(directory.getCanonicalFile()) ||
            !file.isFile() || Files.isSymbolicLink(file.toPath())) continue;
        JSONObject ref = metadata.get(file.getName());
        String mime = ref == null ? MediaProcessor.normalizeMime(null, file.getName()) : ref.optString("mime");
        if (!Set.of("image/jpeg", "image/png", "image/webp", "image/gif").contains(mime)) continue;
        if (file.length() <= 0 || file.length() > Api.MAX_IMAGE) continue;
        target = new File(inputDir, UUID.randomUUID() + extension(mime));
        Files.copy(file.toPath(), target.toPath());
        String name = ref == null ? "reference-" + (restored.size() + 1) + extension(mime) :
            ref.optString("name", file.getName());
        restored.add(new InputImage(target, name, mime, (int) target.length()));
      } catch (IOException e) {
        if (target != null) target.delete();
      }
    }
    return restored;
  }

  public void restoreCodexInputs(Job job, java.util.function.Consumer<Integer> finished) {
    for (InputImage input : List.copyOf(inputs)) removeInput(input);
    if (job.references.isEmpty()) { finished.accept(0); return; }
    importing = true;
    emit("attachment");
    io.execute(() -> {
      List<InputImage> restored = copyRetryImages(job, artifactDir(), new File(getCacheDir(), "inputs"));
      main.post(() -> {
        inputs.addAll(restored);
        importing = false;
        emit("attachment");
        finished.accept(restored.size());
      });
    });
  }

  /** Explicit UI action only. A new task is submitted with today's bound Vault credentials. */
  public void retryJob(Job old, boolean studioConsentConfirmed) {
    if (preview || loadingHistory || submitting || workflowCompleting() || active != null && !terminal(active)) {
      error("请退出预览并等待当前任务结束"); return;
    }
    if (!canRetry(old)) { error("原任务的输入素材已不可用，请重新选择后提交"); return; }
    try {
      JSONObject spec = old.retrySpec;
      switch (spec.getString("type")) {
        case "codex" -> {
          Job job = new Job();
          job.base = base; job.engine = old.engine; job.kind = old.kind; job.task = old.task;
          job.credentialSlot = "codex"; job.mode = spec.getString("mode"); job.prompt = spec.getString("prompt");
          job.model = spec.getString("model"); job.effort = Protocol.nullable(spec, "effort");
          job.created = System.currentTimeMillis(); job.status = "submitting";
          JSONArray refs = spec.getJSONArray("references");
          List<InputImage> images = new ArrayList<>();
          for (int i = 0; i < refs.length(); i++) {
            JSONObject ref = refs.getJSONObject(i);
            File f = retryFile(old, ref);
            images.add(new InputImage(f, ref.getString("name"), ref.getString("mime"), (int) f.length()));
          }
          submitCodex(job, images, Protocol.nullable(spec, "size"), Protocol.nullable(spec, "quality"), null, retryWorkflow(old));
        }
        case "media" -> {
          String kind = spec.getString("kind");
          JSONObject body = new JSONObject(spec.getJSONObject("body").toString());
          if ("studio".equals(kind)) {
            if (!studioConsentConfirmed) { error("请确认所有人物及素材的使用授权"); return; }
            body.getJSONObject("job").put("consent", true);
          }
          JSONObject stored = spec.getJSONObject("fileSlots");
          Map<String, MediaPayload.Slot> slots = new LinkedHashMap<>();
          for (Iterator<String> it = stored.keys(); it.hasNext();) {
            String key = it.next();
            JSONObject ref = stored.getJSONObject(key);
            slots.put(key, new MediaPayload.Slot(retryFile(old, ref), ref.getString("mime")));
          }
          submitGateway(kind, body, slots, null, null, "workflow".equals(old.engine) ? old.task : null, null, retryWorkflow(old));
        }
        case "extract" -> extractDouyinVideo(spec.getString("text"), null);
      }
    } catch (JSONException e) { error("原任务的输入素材已不可用，请重新选择后提交"); }
  }

  private void trimJobs() {
    while (!keepAllJobs && jobs.size() > 30) {
      int i = jobs.size() - 1;
      while (i >= 0 && (jobs.get(i) == active || downloading.contains(downloadKey(jobs.get(i))))) i--;
      if (i < 0) break;
      Job old = jobs.remove(i);
      for (File f : old.files) f.delete();
      for (File f : old.references) f.delete();
      for (File f : old.draftReferences) f.delete();
    }
  }

  private void schedule(Job job, int delay) {
    if (polling != null) polling.cancel(false);
    polling = io.schedule(() -> poll(job), delay, TimeUnit.SECONDS);
  }

  private void poll(Job job) {
    if (active != job || terminal(job) || transferring(job)) return;
    if (!job.usesCodex()) { pollMedia(job); return; }
    try {
      JSONObject response = api(job.base).poll(job.url);
      String status = response.getString("status");
      if (!Set.of("queued", "running", "completed", "needs_input", "failed", "cancelled")
          .contains(status)) throw new JSONException("Unknown status");
      JSONObject raw = response.optJSONObject("result");
      JSONObject result = new JSONObject();
      if (raw != null) {
        for (String field :
            List.of(
                "text",
                "effectiveModel",
                "reasoningEffort",
                "artifacts",
                "usage",
                "questions",
                "backend",
                "taskId")) if (raw.has(field)) result.put(field, raw.get(field));
        JSONObject err = raw.optJSONObject("error");
        if (err != null) {
          String code = err.optString("code", "FAILED");
          result.put("errorCode", TaskFailure.code(code));
          result.put("errorMessage", TaskFailure.describe(code, job.model, job.effort));
        }
      }
      JSONObject finalResult = result;
      main.post(
          () -> {
            if (active != job) return;
            if (!"completed".equals(status)) updateStatus(job, status);
            job.result = finalResult;
            job.message = finalResult.optString("errorMessage", "");
            failures = 0;
            if (Protocol.terminal(status)) {
              if (status.equals("completed")) download(job);
              else active = null;
              if (status.equals("needs_input"))
                job.message = "服务需要更多输入；此版本仅提供 Direct 测试，请调整提示词后创建新任务";
              if (!status.equals("completed")) finishExtract(job, "任务未完成");
              persist();
              emit("job");
            } else {
              persist(); emit("job");
              schedule(job, 2);
            }
          });
    } catch (Exception e) {
      String message = friendly(e);
      boolean stop = e instanceof Api.Failure f && Set.of(401, 403, 404, 410).contains(f.status);
      main.post(
          () -> {
            if (active != job) return;
            job.message = message + (stop ? "；点击重新查询可恢复跟踪" : "；自动重连中，不会重复提交");
            persist();
            emit("job");
            if (!stop) schedule(job, Math.min(30, 3 * ++failures));
            else finishExtract(job, job.message);
          });
    }
  }

  public void resume(Job job) {
    if (transferring(job)) return;
    if (preview || !connected(job)) {
      error("请先连接此任务所属的服务");
      return;
    }
    if (active != null && active != job && !terminal(active)) {
      error("请先完成当前任务的跟踪");
      return;
    }
    if (terminal(job)) {
      if (job.status.equals("completed")) download(job);
      return;
    }
    active = job;
    job.tracking = true;
    failures = 0;
    schedule(job, 0);
    notice = "正在重新查询任务";
    emit("job");
  }

  public void stopTracking(Job job) {
    if (transferring(job)) return;
    job.tracking = false;
    if (active == job) {
      active = null;
      if (polling != null) polling.cancel(false);
    }
    job.message = "已停止本机跟踪，服务端任务状态尚未确认；可随时重新查询。";
    finishExtract(job, job.message);
    persist();
    emit("job");
  }

  public void cancel(Job job) {
    if (transferring(job)) { error("正在传输素材或作品，请等待传输结束"); return; }
    if (!connected(job)) {
      error("请先连接此任务所属的服务");
      return;
    }
    io.execute(
        () -> {
          try {
            if (job.usesCodex()) api(job.base).cancel(job.url);
            else {
              MediaApi client = mediaClient(job.base, slot(job));
              client.cancel(job.url, client.credential());
            }
            main.post(
                () -> {
                  if (!terminal(job) && (active == null || active == job)) {
                    active = job;
                    schedule(job, 0);
                  }
                });
          } catch (Exception e) {
            String message = friendly(e);
            main.post(() -> error(message));
          }
        });
  }

  public File artifactDir() {
    File dir = new File(getFilesDir(), "artifacts");
    dir.mkdirs();
    return dir;
  }

  private final Set<String> downloading = new HashSet<>();

  public void download(Job job) {
    if (!connected(job) || preview || !downloading.add(downloadKey(job))) return;
    updateStatus(job, "downloading");
    job.finished = 0;
    job.stage = "正在下载结果";
    job.message = "";
    job.transferBytes = 0;
    job.transferTotal = expectedDownloadSize(job);
    persist(); emit("job");
    if (!job.usesCodex()) { downloadMedia(job); return; }
    io.execute(
        () -> {
          List<File> files = new ArrayList<>();
          String failure = "";
          try {
            JSONArray artifacts = job.result.optJSONArray("artifacts");
            DownloadProgress progress = new DownloadProgress(job, artifacts);
            if (artifacts != null)
              for (int i = 0; i < artifacts.length(); i++) {
                JSONObject item = artifacts.getJSONObject(i);
                if (!item.optString("kind").equals("image")) continue;
                String mime = item.optString("mimeType", "image/png");
                String ext =
                    switch (mime) {
                      case "image/jpeg" -> ".jpg";
                      case "image/webp" -> ".webp";
                      case "image/gif" -> ".gif";
                      default -> ".png";
                    };
                File out = new File(artifactDir(), job.id + "-" + i + ext);
                if (!out.isFile()) {
                  byte[] bytes = api(job.base).artifact(item.getString("downloadUrl"), progress.listener(i));
                  File part = new File(out + ".part");
                  try {
                    if (item.optLong("size", bytes.length) != bytes.length || bytes.length == 0)
                      throw new IOException("产物下载不完整");
                    Files.write(part.toPath(), bytes);
                    Files.move(part.toPath(), out.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                  } finally { part.delete(); }
                }
                progress.finished(i, out.length());
                files.add(out);
              }
          } catch (Exception e) {
            failure = friendly(e);
          }
          String error = failure;
          main.post(
              () -> {
                finishDownload(job, files, error);
              });
        });
  }


  public void setEngine(String value) {
    if (!Set.of("codex", "media", "llm").contains(value)) throw new IllegalArgumentException();
    engine = value;
    prefs.edit().putString("engine", value).apply();
    emit("settings");
  }

  void downloadAsrModel() {
    if (asrWorking || localAsr.isDownloading() || !localAsr.nativeAvailable()) return;
    asrWorking = true;
    asrProgress = 0;
    emit("asr");
    io.execute(() -> {
      try {
        localAsr.downloadModel((bytes, total) -> {
          int percent = (int)(100 * bytes / Math.max(1, total));
          main.post(() -> {
            if (asrProgress != percent) { asrProgress = percent; emit("asr"); }
          });
        });
      } catch (Exception e) { main.post(() -> error("模型下载未完成，请检查网络或重试")); }
      finally { main.post(() -> { asrWorking = false; asrProgress = localAsr.isModelDownloaded() ? 100 : 0; emit("asr"); }); }
    });
  }

  void deleteAsrModel() {
    if (asrWorking) return;
    asrWorking = true;
    emit("asr");
    io.execute(() -> {
      try { localAsr.deleteModel(); }
      catch (Exception e) { main.post(() -> error("模型删除失败")); }
      finally { main.post(() -> { asrWorking = false; asrProgress = localAsr.isModelDownloaded() ? 100 : 0; emit("asr"); }); }
    });
  }

  public void setKeepAllJobs(boolean keep) {
    keepAllJobs = keep;
    prefs.edit().putBoolean("keepAllJobs", keep).apply();
    trimJobs();
    persist();
    emit("job");
  }

  private static boolean terminal(Job job) {
    return job.usesCodex() ? Protocol.terminal(job.status) : MediaProtocol.terminal(job.status);
  }

  private String llmEndpoint() { return llmBase.isEmpty() ? mediaBase : llmBase; }
  private String llmSlot() { return llmBase.isEmpty() ? "media" : "llm"; }
  private String slot(Job job) {
    if ("studio".equals(job.kind)) return "studio";
    if (job.usesLlm()) return "media".equals(job.credentialSlot) ? "media" : "llm";
    return "media";
  }

  private boolean connected(Job job) {
    if (job.usesCodex()) return base.equals(job.base);
    if (job.usesLlm()) return slot(job).equals(llmSlot()) && llmEndpoint().equals(job.base);
    return ("media".equals(job.engine) || "workflow".equals(job.engine) && "media".equals(job.kind))
        && mediaBase.equals(job.base);
  }

  private synchronized MediaApi mediaClient(String endpoint, String slot) throws Exception {
    String current = switch (slot) {
      case "media", "studio" -> mediaBase;
      case "llm" -> llmBase;
      default -> "";
    };
    if (!endpoint.equals(current) || current.isBlank())
      throw new Api.Failure(400, "请先连接此任务所属的服务");
    String token = vault.readBound(slot, endpoint);
    if (token.isBlank()) throw new Api.Failure(401, "请先填写对应服务的凭证");
    return new MediaApi(endpoint, token);
  }

  public boolean hasToken(String slot) {
    if ("codex".equals(slot)) return hasToken();
    try {
      return !vault.readBound("llm".equals(slot) ? llmSlot() : slot,
          "llm".equals(slot) ? llmEndpoint() : mediaBase).isBlank();
    } catch (Exception e) { return false; }
  }

  private static void checkToken(String token) {
    if (token != null && (token.length() > 4096 || token.chars().anyMatch(Character::isWhitespace)))
      throw new IllegalArgumentException("凭证中含空白字符或长度异常");
  }

  public synchronized boolean configureMedia(String endpoint, String normalToken, String studioToken) {
    if (submitting || workflowCompleting() || refreshingMedia || refreshingLlm || (active != null && !active.usesCodex())) {
      error("请先等待当前操作结束");
      return false;
    }
    try {
      String normalized = Protocol.base(endpoint);
      if (!normalized.equals(mediaBase) && (normalToken == null || studioToken == null))
        throw new IllegalArgumentException("切换服务时请重新输入凭证，未使用的凭证可留空");
      checkToken(normalToken); checkToken(studioToken);
      Map<String, String> tokens = new HashMap<>();
      if (normalToken != null) tokens.put("media", normalToken);
      if (studioToken != null) tokens.put("studio", studioToken);
      vault.writeBoundSlots(tokens, normalized);
      mediaBase = normalized;
      prefs.edit().putString("mediaBase", mediaBase).apply();
      loadMediaCatalogs();
      lastMediaRefresh = lastLlmRefresh = 0;
      emit("settings");
      refreshMediaCatalog(false);
      if (llmBase.isEmpty()) refreshLlmModels(false);
      return true;
    } catch (IllegalArgumentException e) { error(e.getMessage()); }
    catch (Exception e) { error("安全存储写入失败，请重试"); }
    return false;
  }

  public synchronized boolean configureLlm(String endpoint, String token, boolean reuseMedia) {
    if (submitting || workflowCompleting() || refreshingLlm || (active != null && active.usesLlm())) {
      error("请先等待当前操作结束");
      return false;
    }
    try {
      String normalized = reuseMedia ? "" : Protocol.base(endpoint);
      if (!reuseMedia && !normalized.equals(llmBase) && token == null)
        throw new IllegalArgumentException("切换服务时请重新输入凭证");
      checkToken(token);
      if (!reuseMedia && token != null) vault.writeBoundSlots(Map.of("llm", token), normalized);
      llmBase = normalized;
      prefs.edit().putString("llmBase", llmBase).apply();
      loadMediaCatalogs();
      lastLlmRefresh = 0;
      emit("settings");
      refreshLlmModels(false);
      return true;
    } catch (IllegalArgumentException e) { error(e.getMessage()); }
    catch (Exception e) { error("安全存储写入失败，请重试"); }
    return false;
  }

  private String catalogKey(String kind, String endpoint) {
    return kind + "_catalog_" + UUID.nameUUIDFromBytes(endpoint.getBytes(StandardCharsets.UTF_8));
  }

  private void loadMediaCatalogs() {
    mediaCatalog = null;
    llmCatalog = null;
    try { mediaCatalog = MediaProtocol.parseMediaCatalog(new JSONObject(prefs.getString(catalogKey("media", mediaBase), ""))); }
    catch (JSONException ignored) {}
    try { llmCatalog = MediaProtocol.parseLlmCatalog(new JSONObject(prefs.getString(catalogKey("llm", llmEndpoint()), ""))); }
    catch (JSONException ignored) {}
  }

  public void refreshMediaCatalog(boolean force) {
    if (preview || refreshingMedia) return;
    if (force && System.currentTimeMillis() - lastMediaRefresh < 15000) {
      error("手动刷新间隔至少 15 秒，稍后再试"); return;
    }
    String endpoint = mediaBase;
    refreshingMedia = true;
    lastMediaRefresh = System.currentTimeMillis();
    emit("mediaCatalog");
    io.execute(() -> {
      try {
        MediaProtocol.MediaCatalog fetched = mediaClient(endpoint, "media").catalog();
        main.post(() -> {
          refreshingMedia = false;
          if (mediaBase.equals(endpoint)) {
            mediaCatalog = fetched;
            prefs.edit().putString(catalogKey("media", endpoint), fetched.raw().toString()).apply();
          }
          emit("mediaCatalog");
        });
      } catch (Exception e) {
        String message = friendly(e);
        main.post(() -> { refreshingMedia = false; error(message); emit("mediaCatalog"); });
      }
    });
  }

  public void refreshLlmModels(boolean force) {
    if (preview || refreshingLlm) return;
    if (force && System.currentTimeMillis() - lastLlmRefresh < 15000) {
      error("手动刷新间隔至少 15 秒，稍后再试"); return;
    }
    String endpoint = llmEndpoint(), credential = llmSlot();
    refreshingLlm = true;
    lastLlmRefresh = System.currentTimeMillis();
    emit("llmCatalog");
    io.execute(() -> {
      try {
        MediaProtocol.LlmCatalog fetched = mediaClient(endpoint, credential).llmModels();
        main.post(() -> {
          refreshingLlm = false;
          if (llmEndpoint().equals(endpoint) && llmSlot().equals(credential)) {
            llmCatalog = fetched;
            prefs.edit().putString(catalogKey("llm", endpoint), fetched.raw().toString()).apply();
          }
          emit("llmCatalog");
        });
      } catch (Exception e) {
        String message = friendly(e);
        main.post(() -> { refreshingLlm = false; error(message); emit("llmCatalog"); });
      }
    });
  }

  /** These entry points are main-thread state operations; upload and polling run on io. */
  public void submitMediaJob(JSONObject job, Map<String, MediaPayload.Slot> files,
      boolean upscale, String upscaleMode) {
    try { submitGateway("media", MediaProtocol.mediaJob(job, upscale, upscaleMode), files, null, null); }
    catch (JSONException | IllegalArgumentException e) { error("请检查媒体任务参数"); }
  }

  public void submitStudioJob(JSONObject job, Map<String, MediaPayload.Slot> files) {
    try { submitGateway("studio", MediaProtocol.studioJob(job), files, null, null); }
    catch (JSONException | IllegalArgumentException e) { error("请检查高级视频工坊参数及素材授权"); }
  }

  public void submitLlmJob(String profile, String prompt, int maxTokens, String systemPrompt, boolean thinking) {
    try { submitGateway("llm", MediaProtocol.llmJob(profile, prompt, maxTokens, systemPrompt, thinking), Map.of(), null, null); }
    catch (JSONException | IllegalArgumentException e) { error("请检查语言模型参数"); }
  }

  /** The composer may perform video encoding after the history card exists. */
  void submitPreparedMediaJob(JSONObject spec, Map<String, MediaPayload.Slot> slots,
      boolean studio, boolean upscale, String upscaleMode,
      MediaProtocol.VideoLimits limits, long binaryBudget) {
    try {
      JSONObject body = studio ? MediaProtocol.studioJob(spec) : MediaProtocol.mediaJob(spec, upscale, upscaleMode);
      submitGateway(studio ? "studio" : "media", body, slots, null, null, null,
          new MediaPreparation(studio, limits, binaryBudget));
    } catch (JSONException | IllegalArgumentException e) { error("请检查媒体任务参数及素材授权"); }
  }

  private record MediaPreparation(boolean studio, MediaProtocol.VideoLimits limits, long binaryBudget) {}

  private Map<String, MediaPayload.Slot> prepareMedia(Map<String, MediaPayload.Slot> snapshot,
      MediaPreparation prep, List<File> temps) throws IOException {
    Map<String, MediaPayload.Slot> prepared = new LinkedHashMap<>();
    int videoCount = (int)snapshot.values().stream().filter(x -> x.mime().startsWith("video/")).count();
    var entries = new ArrayList<>(snapshot.entrySet());
    entries.sort(Comparator.comparing(e -> e.getValue().mime().startsWith("video/")));
    for (var entry : entries) {
      MediaPayload.Slot value = entry.getValue();
      if (value.mime().startsWith("image/")) {
        File dst = File.createTempFile("prepared-", ".jpg", getCacheDir()); temps.add(dst);
        MediaProcessor.prepareImageForMedia(this, value.file(),
            prep.studio() ? MediaProcessor.STUDIO_PIXELS : MediaProcessor.MEDIA_PIXELS,
            MediaProcessor.MEDIA_EDGE, dst);
        prepared.put(entry.getKey(), new MediaPayload.Slot(dst, "image/jpeg"));
      } else if (value.mime().startsWith("video/")) {
        MediaProcessor.VideoMeta meta = MediaProcessor.probeVideo(this, value.file());
        if (meta.durationMs() > prep.limits().durationMs()) throw new IOException("视频时长超过限制");
        File dst = File.createTempFile("prepared-", ".mp4", getCacheDir()); temps.add(dst);
        long used = prepared.values().stream().mapToLong(x -> x.file().length()).sum();
        long budget = Math.min(MediaPayload.MAX_VIDEO, (prep.binaryBudget() - used) / videoCount--);
        if (budget < 1024) throw new IOException("素材合计过大");
        MediaProcessor.prepareVideo(this, value.file(), 0, 0, prep.limits().pixels(), prep.limits().frames(), budget, dst);
        prepared.put(entry.getKey(), new MediaPayload.Slot(dst, "video/mp4"));
      } else prepared.put(entry.getKey(), value);
    }
    if (prepared.values().stream().mapToLong(x -> x.file().length()).sum() > prep.binaryBudget())
      throw new IOException("素材合计过大");
    return prepared;
  }

  public interface ExtractCallback {
    /** Called on main after artifact download, or on terminal failure; job may be null if submission failed. */
    void finished(Job job, String error);
  }
  private final Map<Job, ExtractCallback> extracts = new IdentityHashMap<>();

  private boolean workflowCompleting() {
    return extracts.keySet().stream().anyMatch(j -> "workflow".equals(j.engine));
  }

  /** Completion callbacks run on main after results and local artifacts are available.
   * On failure they receive null; the original job and error remain in history. */
  public void submitWorkflowCodexText(String subTaskLabel, String prompt, String modelId, String effort,
      WorkflowHistory.Snapshot workflow, java.util.function.Consumer<Job> onComplete) {
    submitWorkflowCodex(subTaskLabel, prompt, modelId, effort, "text", null, null, List.of(), workflow, onComplete);
  }

  public void submitWorkflowCodexImage(String subTaskLabel, String prompt, String modelId, String effort,
      String size, String quality, boolean upscaleAfter, String upscaleMode, WorkflowHistory.Snapshot workflow, java.util.function.Consumer<Job> onComplete) {
    submitWorkflowCodexImage(subTaskLabel, prompt, modelId, effort, size, quality, upscaleAfter, upscaleMode, List.of(), workflow, onComplete);
  }
  public void submitWorkflowCodexImage(String subTaskLabel, String prompt, String modelId, String effort,
      String size, String quality, boolean upscaleAfter, String upscaleMode, List<InputImage> images,
      WorkflowHistory.Snapshot workflow, java.util.function.Consumer<Job> onComplete) {
    submitWorkflowCodex(subTaskLabel, prompt, modelId, effort, "image", size, quality, images, workflow, job -> {
      if (job == null || !upscaleAfter || job.files.isEmpty() || !hasToken("media")) {
        if (job != null && upscaleAfter && !hasToken("media")) error("未配置媒体工坊，已保留原始生成图");
        if (onComplete != null) onComplete.accept(job);
        return;
      }
      upscaleWorkflowImage(subTaskLabel, job, upscaleMode, onComplete);
    });
  }

  private void upscaleWorkflowImage(String label, Job original, String mode, java.util.function.Consumer<Job> complete) {
    String endpoint = mediaBase;
    workflows.preparing = true; emit("workflow");
    io.execute(() -> {
      File temp = null;
      try {
        temp = File.createTempFile("workflow-upscale-", ".jpg", getCacheDir());
        MediaProcessor.prepareImageForMedia(this, original.files.get(0), MediaProcessor.MEDIA_PIXELS,
            MediaProcessor.MEDIA_EDGE, temp);
        JSONObject spec = new JSONObject().put("capability", "image_upscale").put("profile", mode);
        File prepared = temp;
        main.post(() -> {
          workflows.preparing = false;
          if (!endpoint.equals(mediaBase) || preview || active != null || submitting) {
            prepared.delete();
            error("连接或任务状态已变化，已保留原始生成图");
            if (complete != null) complete.accept(original);
            emit("workflow");
            return;
          }
          submitWorkflowMedia(label + " · 超清", spec, Map.of("image", new MediaPayload.Slot(prepared, "image/jpeg")),
              false, null, retryWorkflow(original), enhanced -> {
                prepared.delete();
                if (enhanced == null || enhanced.files.isEmpty()) {
                  error("超清未完成，已保留原始生成图");
                  if (complete != null) complete.accept(original);
                } else if (complete != null) complete.accept(enhanced);
              });
          emit("workflow");
        });
      } catch (Exception e) {
        if (temp != null) temp.delete();
        main.post(() -> {
          workflows.preparing = false;
          error("超清素材准备失败，已保留原始生成图");
          if (complete != null) complete.accept(original);
          emit("workflow");
        });
      }
    });
  }

  private void submitWorkflowCodex(String label, String prompt, String modelId, String effort, String mode,
      String size, String quality, List<InputImage> images, WorkflowHistory.Snapshot workflow, java.util.function.Consumer<Job> complete) {
    if (preview || loadingHistory || submitting || workflowCompleting() || active != null ||
        !hasToken() || modelId == null || modelId.isBlank() || prompt == null || prompt.isBlank() || prompt.length() > 100000) {
      error("请检查连接、模型和提示词，并等待当前任务结束");
      if (complete != null) complete.accept(null);
      return;
    }
    Job job = new Job();
    job.engine = "workflow"; job.kind = "codex"; job.task = label; job.credentialSlot = "codex";
    job.base = base; job.mode = mode; job.prompt = prompt; job.model = modelId; job.effort = effort;
    job.created = System.currentTimeMillis(); job.status = "submitting";
    submitCodex(job, images, size, quality, workflowCallback(complete), workflow);
  }

  private ExtractCallback workflowCallback(java.util.function.Consumer<Job> complete) {
    return (job, failure) -> {
      if (complete != null) complete.accept(failure == null || failure.isEmpty() ? job : null);
    };
  }

  public void submitWorkflowLocalLlm(String subTaskLabel, String profile, String prompt, int maxTokens,
      String systemPrompt, boolean thinking, WorkflowHistory.Snapshot workflow, java.util.function.Consumer<Job> onComplete) {
    try {
      submitGateway("llm", MediaProtocol.llmJob(profile, prompt, maxTokens, systemPrompt, thinking),
          Map.of(), null, workflowCallback(onComplete), subTaskLabel, null, workflow);
    } catch (JSONException | IllegalArgumentException e) {
      error("请检查语言模型参数");
      if (onComplete != null) onComplete.accept(null);
    }
  }

  public void submitWorkflowMedia(String subTaskLabel, JSONObject jobBody, Map<String, MediaPayload.Slot> slots,
      boolean upscale, String upscaleMode, WorkflowHistory.Snapshot workflow, java.util.function.Consumer<Job> onComplete) {
    try {
      MediaPreparation prep = "image_to_image".equals(jobBody.optString("capability")) && !slots.isEmpty()
          ? new MediaPreparation(false, MediaProtocol.videoLimits(mediaCatalog, null),
              Math.min(MediaPayload.MAX_BINARY, MediaProtocol.maxBodyBytes(mediaCatalog) * 3 / 4 - 1024)) : null;
      submitGateway("media", MediaProtocol.mediaJob(jobBody, upscale, upscaleMode), slots, null,
          workflowCallback(onComplete), subTaskLabel, prep, workflow);
    } catch (JSONException | IllegalArgumentException e) {
      error("请检查工作流媒体参数");
      if (onComplete != null) onComplete.accept(null);
    }
  }

  public void extractDouyinVideo(String shareText, ExtractCallback callback) {
    try { submitGateway("extract", MediaProtocol.extractRequest(shareText), Map.of(), shareText, callback); }
    catch (JSONException | IllegalArgumentException e) {
      String message = "请输入有效的视频分享内容";
      error(message);
      if (callback != null) callback.finished(null, message);
    }
  }

  private void finishExtract(Job job, String message) {
    ExtractCallback callback = extracts.remove(job);
    if (callback != null) callback.finished(job, message);
  }

  private void submitGateway(String kind, JSONObject body, Map<String, MediaPayload.Slot> slots,
      String shareText, ExtractCallback callback) {
    submitGateway(kind, body, slots, shareText, callback, null);
  }

  private void submitGateway(String kind, JSONObject body, Map<String, MediaPayload.Slot> slots,
      String shareText, ExtractCallback callback, String workflowLabel) {
    submitGateway(kind, body, slots, shareText, callback, workflowLabel, null);
  }

  private void submitGateway(String kind, JSONObject body, Map<String, MediaPayload.Slot> slots,
      String shareText, ExtractCallback callback, String workflowLabel, MediaPreparation preparation) {
    submitGateway(kind, body, slots, shareText, callback, workflowLabel, preparation, null);
  }
  private void submitGateway(String kind, JSONObject body, Map<String, MediaPayload.Slot> slots,
      String shareText, ExtractCallback callback, String workflowLabel, MediaPreparation preparation, WorkflowHistory.Snapshot workflow) {
    if (preview || loadingHistory || submitting || workflowCompleting() || (active != null && !terminal(active))) {
      String message = "请退出预览并等待当前任务结束";
      error(message);
      if (callback != null) callback.finished(null, message);
      return;
    }
    Job job = new Job();
    job.engine = "llm".equals(kind) ? "llm" : "media";
    job.kind = kind;
    job.base = "llm".equals(kind) ? llmEndpoint() : mediaBase;
    job.credentialSlot = "llm".equals(kind) ? llmSlot() : "studio".equals(kind) ? "studio" : "media";
    JSONObject spec = body.optJSONObject("job");
    job.prompt = shareText != null ? shareText : spec.optString("prompt", "");
    job.model = spec == null ? "视频提取" : spec.optString("profile", spec.optString("task", kind));
    job.task = spec == null ? "extract" : spec.optString("capability", spec.optString("task", kind));
    if (workflowLabel != null) {
      job.engine = "workflow";
      job.task = workflowLabel;
      JSONArray shots = spec == null ? null : spec.optJSONArray("shots");
      if (shots != null && shots.length() > 0) {
        StringJoiner summary = new StringJoiner("\n");
        for (int i = 0; i < shots.length(); i++) {
          JSONObject shot = shots.optJSONObject(i);
          if (shot != null) summary.add((i + 1) + ". " + shot.optString("prompt"));
        }
        job.prompt = summary.toString();
      }
      if (job.prompt.isBlank()) job.prompt = workflowLabel;
    }
    job.mode = "text";
    job.status = "submitting";
    job.created = System.currentTimeMillis();
    Map<String, MediaPayload.Slot> files = new LinkedHashMap<>(slots);
    long maxBody = MediaProtocol.maxBodyBytes("llm".equals(kind) && !"media".equals(llmSlot()) ? null : mediaCatalog);
    beginUpload(job);
    io.execute(() -> {
      File payload = new File(getCacheDir(), "request-" + UUID.randomUUID() + ".json");
      boolean sent = false;
      List<File> preparedTemps = new ArrayList<>();
      try {
        if (preparation != null) {
          Map<String, MediaPayload.Slot> prepared = prepareMedia(files, preparation, preparedTemps);
          files.clear(); files.putAll(prepared);
        }
        MediaApi client = mediaClient(job.base, job.credentialSlot);
        JSONObject response;
        JSONObject retry = new JSONObject();
        if (shareText != null) {
          retry.put("type", "extract").put("text", shareText);
        } else {
          JSONObject fileSlots = new JSONObject();
          Map<String, MediaPayload.Slot> savedSlots = new LinkedHashMap<>();
          for (Map.Entry<String, MediaPayload.Slot> entry : files.entrySet()) {
            MediaPayload.Slot slot = entry.getValue();
            File copy = saveReference(job, slot.file(), slot.mime());
            fileSlots.put(entry.getKey(), new JSONObject().put("filename", copy.getName()).put("mime", slot.mime()));
            savedSlots.put(entry.getKey(), new MediaPayload.Slot(copy, slot.mime()));
          }
          files.clear(); files.putAll(savedSlots);
          retry.put("type", "media").put("kind", kind).put("body", body).put("fileSlots", fileSlots);
        }
        saveWorkflowDraft(job, retry, workflow);
        job.retrySpec = MediaProtocol.replaySnapshot(retry, currentSecrets());
        main.post(this::persist);
        if (shareText != null) {
          Files.write(payload.toPath(), body.toString().getBytes(StandardCharsets.UTF_8));
          sent = true;
          response = client.submitExtract(payload, transferListener(job, "uploading"));
        } else {
          MediaPayload.write(payload, body, files, maxBody);
          sent = true;
          response = client.submitJob(payload, client.credential(), transferListener(job, "uploading"));
        }
        String id = response.getString("jobId"), url = response.getString("statusUrl");
        main.post(() -> {
          submitting = false;
          accepted(job, id, url);
          if (callback != null) extracts.put(job, callback);
          trimJobs(); persist(); emit("job");
          failures = 0; schedule(job, 1);
        });
      } catch (Exception e) {
        String message = sent && !(e instanceof Api.Failure)
            ? "提交响应未收到，服务可能已创建任务，请勿重复提交"
            : !sent && e instanceof IOException && !(e instanceof Api.Failure)
                ? "素材准备失败，请检查文件大小与存储空间" : friendly(e);
        main.post(() -> {
          failUpload(job, message);
          if (callback != null) callback.finished(null, message);
        });
      } finally { payload.delete(); preparedTemps.forEach(File::delete); }
    });
  }

  private void pollMedia(Job job) {
    try {
      MediaApi client = mediaClient(job.base, slot(job));
      JSONObject response = client.poll(job.url, client.credential());
      if (!job.id.equals(response.getString("jobId")) || !job.kind.equals(response.getString("kind")))
        throw new JSONException("Invalid job response");
      String status = response.getString("status");
      if (!Set.of("queued", "running", "upscaling", "completed", "failed", "cancelled").contains(status))
        throw new JSONException("Invalid status");
      String stage = response.optString("stage", status);
      JSONObject result = new JSONObject(), meta = new JSONObject();
      JSONObject raw = response.optJSONObject("result");
      if (raw != null) {
        for (String field : List.of("text", "task", "profile", "upscaled", "upscaleModel", "title",
            "duration", "width", "height", "fps", "stats", "gpus")) {
          if (raw.has(field)) { result.put(field, raw.get(field)); if (!field.equals("text")) meta.put(field, raw.get(field)); }
        }
        if ("failed".equals(status)) {
          JSONObject err = raw.optJSONObject("error");
          result.put("errorMessage", MediaProtocol.describeError(err == null ? raw.optString("code") : err.optString("code")));
        }
        JSONArray artifacts = raw.optJSONArray("artifacts");
        if (artifacts != null) {
          JSONArray items = new JSONArray();
          Set<Integer> indexes = new HashSet<>();
          for (int i = 0; i < artifacts.length(); i++) {
            JSONObject item = artifacts.getJSONObject(i);
            int index = item.getInt("index");
            String mime = item.getString("mime");
            long size = item.getLong("size");
            if (index < 0 || !indexes.add(index) || size <= 0 || size > MediaApi.MAX_ARTIFACT
                || !mime.matches("(image|audio|video)/[a-zA-Z0-9.+-]+")) throw new JSONException("Invalid artifact");
            String url = item.getString("url");
            if (!Protocol.serviceLink(job.base, url).equals(Protocol.endpoint(job.base, "v1/jobs/" + job.id + "/artifacts/" + index)))
              throw new JSONException("Invalid artifact link");
            items.put(new JSONObject().put("index", index).put("mime", mime).put("mimeType", mime)
                .put("kind", mime.substring(0, mime.indexOf('/'))).put("size", size).put("url", url));
          }
          result.put("artifacts", items);
        }
      }
      if ("failed".equals(status) && !result.has("errorMessage"))
        result.put("errorMessage", MediaProtocol.describeError(null));
      main.post(() -> {
        if (active != job) return;
        if (!"completed".equals(status)) updateStatus(job, status);
        job.stage = stage;
        job.result = result;
        job.mediaMeta = meta;
        job.upscaled = result.optBoolean("upscaled");
        job.upscaleModel = result.optString("upscaleModel", "");
        job.message = result.optString("errorMessage", "");
        failures = 0;
        if (status.equals("completed")) download(job);
        else if (terminal(job)) {
          active = null;
          finishExtract(job, status.equals("cancelled") ? "任务已取消" : job.message);
        } else schedule(job, 2);
        persist(); emit("job");
      });
    } catch (Exception e) {
      String message = friendly(e);
      boolean stop = e instanceof Api.Failure f && Set.of(400, 401, 403, 404, 410).contains(f.status);
      main.post(() -> {
        if (active != job) return;
        job.message = message + (stop ? "；点击重新查询可恢复跟踪" : "；自动重连中，不会重复提交");
        persist(); emit("job");
        if (!stop) schedule(job, Math.min(30, 3 * ++failures));
        else finishExtract(job, job.message);
      });
    }
  }

  private String downloadKey(Job job) {
    return job.engine + "|" + job.kind + "|" + job.base + "|" + job.id;
  }

  private void downloadMedia(Job job) {
    io.execute(() -> {
      List<File> files = new ArrayList<>();
      String failure = "";
      try {
        JSONArray artifacts = job.result.optJSONArray("artifacts");
        DownloadProgress progress = new DownloadProgress(job, artifacts);
        if (artifacts != null && artifacts.length() > 0) {
          MediaApi client = mediaClient(job.base, slot(job));
          String prefix = UUID.nameUUIDFromBytes(downloadKey(job).getBytes(StandardCharsets.UTF_8)).toString();
          for (int i = 0; i < artifacts.length(); i++) {
            JSONObject item = artifacts.getJSONObject(i);
            int index = item.getInt("index");
            String mime = item.getString("mime");
            long size = item.getLong("size");
            if (index < 0 || size <= 0 || size > MediaApi.MAX_ARTIFACT) throw new JSONException("Invalid artifact");
            String url = item.getString("url");
            if (!Protocol.serviceLink(job.base, url).equals(Protocol.endpoint(job.base, "v1/jobs/" + job.id + "/artifacts/" + index)))
              throw new JSONException("Invalid artifact link");
            File out = new File(artifactDir(), prefix + "-" + index + extension(mime));
            if (!out.isFile() || out.length() != size) client.downloadArtifact(url, client.credential(), out, progress.listener(i));
            if (out.length() != size) { out.delete(); throw new IOException("产物下载不完整"); }
            progress.finished(i, out.length());
            files.add(out);
          }
        }
      } catch (Exception e) { failure = friendly(e); }
      String message = failure;
      main.post(() -> {
        finishDownload(job, files, message);
      });
    });
  }

  private static long expectedDownloadSize(Job job) {
    JSONArray artifacts = job.result.optJSONArray("artifacts");
    long total = 0;
    if (artifacts != null) for (int i = 0; i < artifacts.length(); i++) {
      JSONObject item = artifacts.optJSONObject(i);
      if (item == null || item.optLong("size", 0) <= 0) return 0;
      total += item.optLong("size");
    }
    return total;
  }

  private final class DownloadProgress {
    final long[] sizes;
    long received;
    final Api.ProgressListener listener;
    DownloadProgress(Job job, JSONArray artifacts) {
      sizes = new long[artifacts == null ? 0 : artifacts.length()];
      for (int i = 0; i < sizes.length; i++) sizes[i] = artifacts.optJSONObject(i).optLong("size", 0);
      listener = transferListener(job, "downloading");
    }
    Api.ProgressListener listener(int index) {
      return (done, total) -> {
        if (total > 0) sizes[index] = total;
        long expected = 0;
        for (long size : sizes) { if (size <= 0) { expected = 0; break; } expected += size; }
        listener.onProgress(received + done, expected);
      };
    }
    void finished(int index, long bytes) {
      listener(index).onProgress(bytes, bytes);
      received += bytes;
    }
  }

  private void finishDownload(Job job, List<File> files, String message) {
    downloading.remove(downloadKey(job));
    if (active == job) active = null;
    job.files = files;
    job.message = message;
    job.transferBytes = job.transferTotal = 0;
    updateStatus(job, message.isEmpty() ? "completed" : "failed");
    job.stage = message.isEmpty() ? "completed" : "下载失败";
    trimJobs(); persist(); emit("job");
    finishExtract(job, message);
  }

  private static String extension(String mime) {
    return switch (mime) {
      case "image/jpeg" -> ".jpg"; case "image/png" -> ".png"; case "image/webp" -> ".webp";
      case "image/gif" -> ".gif"; case "audio/wav", "audio/x-wav" -> ".wav";
      case "audio/mpeg", "audio/mp3" -> ".mp3"; case "audio/flac" -> ".flac";
      case "audio/mp4", "audio/m4a", "audio/x-m4a" -> ".m4a"; case "audio/aac" -> ".aac"; case "audio/ogg" -> ".ogg";
      case "audio/amr" -> ".amr"; case "audio/webm", "video/webm" -> ".webm";
      case "video/mp4" -> ".mp4"; case "video/quicktime" -> ".mov";
      default -> ".bin";
    };
  }

  public void deleteJob(Job job) {
    if (submitting || active == job || downloading.contains(downloadKey(job))) { error("请先结束任务跟踪或下载"); return; }
    if (jobs.remove(job)) {
      for (File f : job.files) f.delete();
      for (File f : job.references) f.delete();
      for (File f : job.draftReferences) f.delete();
      finishExtract(job, "任务记录已删除");
      persist(); emit("job");
    }
  }

  /** Private persisted data, including artwork, character images and offline model files. */
  public long storageUsedBytes() { return sizeOf(getFilesDir()); }
  private static long sizeOf(File path) {
    if (path.isFile()) return path.length();
    long total = 0;
    File[] files = path.listFiles();
    if (files != null) for (File f : files) total += sizeOf(f);
    return total;
  }
  public void importImages(List<Uri> uris) {
    if (importing) return;
    importing = true;
    emit("attachment");
    List<InputImage> existing = List.copyOf(inputs);
    io.execute(
        () -> {
          List<InputImage> added = new ArrayList<>();
          String failed = "";
          try {
            int total = existing.stream().mapToInt(InputImage::bytes).sum();
            File dir = new File(getCacheDir(), "inputs");
            dir.mkdirs();
            for (Uri uri : uris) {
              String mime = getContentResolver().getType(uri);
              if (!Set.of("image/jpeg", "image/png", "image/webp", "image/gif")
                  .contains(mime == null ? "" : mime))
                throw new IOException("请选择 PNG、JPEG、WebP 或 GIF 图片");
              byte[] bytes;
              try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException();
                bytes = Api.readLimited(in, Api.MAX_IMAGE);
              }
              total += bytes.length;
              if (total > Api.MAX_IMAGES) throw new IOException("参考图片合计超过 50 MiB，请减少图片");
              android.graphics.BitmapFactory.Options bounds =
                  new android.graphics.BitmapFactory.Options();
              bounds.inJustDecodeBounds = true;
              android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
              if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
                throw new IOException("图片格式损坏，请重新选择");
              String extension =
                  switch (mime) {
                    case "image/jpeg" -> ".jpg";
                    case "image/webp" -> ".webp";
                    case "image/gif" -> ".gif";
                    default -> ".png";
                  };
              File out = new File(dir, UUID.randomUUID() + extension);
              Files.write(out.toPath(), bytes);
              added.add(
                  new InputImage(
                      out,
                      "reference-" + (existing.size() + added.size() + 1) + extension,
                      mime,
                      bytes.length));
            }
          } catch (Exception e) {
            for (InputImage image : added) image.file.delete();
            added.clear();
            failed =
                e instanceof IOException && e.getMessage() != null && !e.getMessage().contains(":")
                    ? e.getMessage()
                    : "图片读取失败，请重新选择";
          }
          String message = failed;
          main.post(
              () -> {
                inputs.addAll(added);
                importing = false;
                if (!message.isEmpty()) error(message);
                emit("attachment");
              });
        });
  }

  public void removeInput(InputImage image) {
    if (submitting) {
      error("上传期间请保留参考图片，提交结束后可移除");
      return;
    }
    inputs.remove(image);
    image.file.delete();
    emit("attachment");
  }

  public void clearHistory() {
    if (active != null || submitting || !downloading.isEmpty()) {
      error("任务运行或下载期间请保留记录");
      return;
    }
    List<Job> removed = List.copyOf(jobs);
    jobs.clear();
    persist();
    emit("job");
    io.execute(
        () -> {
          for (Job job : removed) {
            for (File f : job.files) f.delete();
            for (File f : job.references) f.delete();
            for (File f : job.draftReferences) f.delete();
          }
          main.post(() -> emit("storage"));
        });
  }

  void persist() {
    if (preview) return;
    try {
      JSONArray list = new JSONArray();
      Collection<String> secrets = currentSecrets();
      for (Job job : jobs) list.put(MediaProtocol.replaySnapshot(job.json(), secrets));
      String data = list.toString();
      // Serial disk writes preserve task ordering, and atomic rename avoids partially written
      // history.
      historyWriter.execute(
          () -> {
            try {
              File temp = new File(getFilesDir(), "jobs.tmp");
              Files.write(temp.toPath(), data.getBytes(StandardCharsets.UTF_8));
              Files.move(
                  temp.toPath(),
                  new File(getFilesDir(), "jobs.json").toPath(),
                  StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
              main.post(() -> error("任务记录保存失败，请检查可用空间"));
            }
          });
    } catch (JSONException ignored) {
    }
  }

  private final ExecutorService historyWriter = Executors.newSingleThreadExecutor();

  public void enterPreview(boolean enabled) {
    if (active != null || submitting || workflowCompleting() || refreshing) {
      error("请先等待当前操作结束");
      return;
    }
    preview = enabled;
    if (enabled) {
      try {
        catalog =
            Protocol.parseCatalog(
                new JSONObject(
                    "{\"source\":\"ui-preview\",\"updatedAt\":null,\"stale\":false,\"models\":[{\"id\":\"demo-prism\",\"displayName\":\"Prism"
                        + " · 演示模型\",\"reasoningLevels\":[\"light\",\"focused\",\"deep\"],\"defaultReasoning\":\"focused\",\"inputModalities\":[\"text\",\"image\"]}]}"));
        model = "demo-prism";
        effort = "focused";
        manual = false;
        localCatalog = false;
      } catch (Exception ignored) {
      }
    } else {
      loadSelection();
      loadCatalog();
      refresh(false);
    }
    emit("settings");
  }

  public void error(String message) {
    notice = message;
    emit("error");
  }

  static String friendly(Exception e) {
    if (e instanceof Api.Failure) return e.getMessage();
    if (e instanceof java.net.UnknownHostException) return "服务域名解析失败，请检查手机网络或 DNS";
    if (e instanceof java.net.SocketTimeoutException) return "连接服务超时，请检查网络后重新查询";
    if (e instanceof javax.net.ssl.SSLException) return "HTTPS 握手或证书验证失败，请检查服务证书与系统时间";
    if (e instanceof IllegalArgumentException) return "服务地址或响应地址不符合预期，请检查 HTTPS 与路径前缀";
    if (e instanceof JSONException) return "服务响应格式异常，已保留已有目录与任务";
    return "网络连接中断或超时，请检查服务与网络";
  }
}
