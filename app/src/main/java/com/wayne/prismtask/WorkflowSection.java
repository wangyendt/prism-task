package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import static com.wayne.prismtask.WorkflowProtocol.*;
import com.wayne.prismtask.WorkflowDrafts.ScriptInput;
import com.wayne.prismtask.WorkflowDrafts.LastOutline;
import android.app.AlertDialog;
import android.content.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.json.*;

/** Dedicated native composers. All network jobs use PrismApp's existing tracking and history. */
final class WorkflowSection {
  private final MainActivity a;
  private final UiKit ui;
  WorkflowSection(MainActivity a) { this.a = a; ui = new UiKit(a); }
  private PrismApp app() { return a.app; }
  private WorkflowDrafts d() { return app().workflows; }
  private void refresh() { app().emit("workflow"); }
  private void switchTo(String tab) { d().tab = tab; refresh(); }
  private boolean busy() { return d().working || d().preparing || d().libraryBusy || d().kids.batchActive; }
  private void warn(String message) { app().error(message); }
  private LinearLayout card(String title) {
    a.gap(a.content, 16);
    LinearLayout c = a.card(a.content);
    a.eyebrow(c, title);
    return c;
  }
  private void gap(LinearLayout c) { a.gap(c, 10); }
  private void prompt(LinearLayout c, String hint, Supplier<String> get, Consumer<String> set) {
    EditText edit = ui.edit(c, UiKit.safe(get.get()), hint, true, set);
    promptVoice(c, edit, get, set);
  }
  private void promptVoice(LinearLayout c, EditText edit, Supplier<String> get, Consumer<String> set) {
    gap(c);
    ui.button(c, "🎙 语音转文字", () -> a.voice.open(edit, new WorkflowDrafts.Dictation(get, set)));
  }
  private Runnable premisePrompt(LinearLayout c, String hint, Supplier<String> get, Consumer<String> set,
      List<DirectorCharacter> characters) {
    EditText edit = ui.edit(c, UiKit.safe(get.get()), hint, true, set);
    Runnable refreshNames = () -> {};
    if (!characters.isEmpty()) {
      HorizontalScrollView strip = new HorizontalScrollView(a);
      strip.setHorizontalScrollBarEnabled(false);
      LinearLayout names = a.horizontal();
      strip.addView(names);
      c.addView(strip, new LinearLayout.LayoutParams(-1, -2));
      refreshNames = () -> {
        names.removeAllViews();
        List<String> labels = castNames(characters);
        strip.setVisibility(labels.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
        for (String name : labels) {
          TextView chip = a.pill("+ " + name, false, () -> {
            CastNameInsertion insertion = castNameInsertion(edit.getText().toString(), name,
                edit.hasFocus(), edit.getSelectionStart(), edit.getSelectionEnd());
            edit.getText().replace(insertion.start(), insertion.end(), insertion.text());
            edit.setSelection(insertion.start() + insertion.text().length());
          });
          chip.setMinimumHeight(a.dp(34));
          chip.setPadding(a.dp(10), a.dp(5), a.dp(10), a.dp(5));
          chip.setSingleLine(true);
          LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
          if (names.getChildCount() > 0) params.leftMargin = a.dp(6);
          names.addView(chip, params);
        }
      };
      refreshNames.run();
    }
    promptVoice(c, edit, get, set);
    return refreshNames;
  }
  private void btn(LinearLayout c, String label, Runnable action) { gap(c); ui.button(c, label, action); }
  private void submit(String label, Runnable action) {
    a.gap(a.content, 16);
    ui.submit(a.content, label, action, busy());
  }
  private void choose(LinearLayout c, String[] ids, String[] labels, String selected, Consumer<String> set) {
    ui.chips(c, ids, labels, selected, v -> { set.accept(v); refresh(); });
  }
  private void choices(LinearLayout c, String[] ids, String selected, Consumer<String> set) {
    choose(c, ids, ids, selected, set);
  }
  void render() {
    a.title("WORKFLOWS / 工作流", "从想法到作品", "角色、剧本与分镜，在独立工作台中持续创作。");
    ui.segmented(a.content, new String[]{"director","kids","script"},
        new String[]{"导演模式","小朋友模式","剧本生成"}, d().tab, this::switchTo);
    if (app().preview) a.hint(a.content, "界面预览：请连接服务并退出预览后生成。", CORAL);
    if (busy()) a.hint(a.content, "正在准备素材或处理工作流，请稍候。", MINT);
    WorkflowDrafts.ScriptRun run = d().scriptRun;
    if (run != null) {
      a.hint(a.content, run.stopped ? "已停止后续生成，等待当前任务结束…" : run.stage + " · 可在任务页查看进度或取消当前任务", MINT);
      if (!run.stopped) btn(a.content, "停止后续生成", () -> { run.stopped = true; refresh(); });
    }
    // Fresh Director drafts do not need the Kids library. Keep resolving links
    // when restoring or transferring an existing library-backed cast.
    boolean needsLibrary = switch (d().tab) {
      case "kids" -> true;
      case "script" -> "kids".equals(d().script.target) || hasLibraryLinks(d().script.characters)
          || hasLibraryLinks(d().script.generatedCharacters);
      default -> hasLibraryLinks(d().director.characters);
    };
    if (needsLibrary && !d().libraryLoaded && !d().libraryBusy && app().characterLibrary != null)
      loadLibrary();
    switch (d().tab) {
      case "kids" -> kids();
      case "script" -> script();
      default -> director();
    }
    if (app().active != null) btn(a.content, "查看运行中的任务", () -> {
      a.selectedJob = app().active; a.page = "result"; a.render();
    });
  }
  private static boolean hasLibraryLinks(List<DirectorCharacter> characters) {
    return characters.stream().anyMatch(ch -> ch.libraryId() != null || ch.id().startsWith("legacy-cast-"));
  }

  // ---- Shared model and output selectors ----
  private void codex(LinearLayout c, WorkflowDrafts.Codex model) {
    a.eyebrow(c, "MODELS / CodexTask");
    Protocol.Catalog catalog = app().catalog;
    if (model.model.isBlank() && catalog != null && !catalog.models().isEmpty()) {
      Protocol.Model first = catalog.find(app().model);
      if (first == null) first = catalog.models().get(0);
      model.model = first.id(); model.effort = first.defaultLevel();
    }
    Protocol.Model m = catalog == null ? null : catalog.find(model.model);
    a.hint(c, catalog == null ? "暂无目录，请配置连接或输入手动模型 ID。"
        : app().localCatalog || catalog.stale() ? "缓存目录 · 请刷新以确认可用性" : "实时目录 · " + catalog.models().size() + " 个模型", MUTED);
    btn(c, model.model.isBlank() ? "选择模型" : UiKit.safe(m == null ? model.model : m.name()), () -> {
      if (catalog == null) { manualModel(model); return; }
      String[] labels = catalog.models().stream().map(x -> UiKit.safe(x.name() + "\n" + x.id())).toArray(String[]::new);
      UiKit.showModal(new AlertDialog.Builder(a).setTitle("选择主模型").setItems(labels, (dialog, index) -> {
        Protocol.Model selected = catalog.models().get(index);
        model.model = selected.id(); model.effort = selected.defaultLevel(); model.manual = false; refresh();
      }).setNegativeButton("取消", null));
    });
    a.hint(c, model.manual ? "手动 ID · " + model.model : model.model, MINT);
    btn(c, app().refreshing ? "正在刷新目录…" : "刷新模型目录", () -> app().refresh(true));
    btn(c, "手动输入模型 ID", () -> manualModel(model));
    gap(c);
    a.eyebrow(c, "REASONING / 思考等级");
    List<String> values = new ArrayList<>(List.of(""));
    List<String> labels = new ArrayList<>(List.of("服务默认"));
    if (m != null) for (String level : m.levels()) {
      values.add(level); labels.add(UiKit.safe(level + (Objects.equals(level, m.defaultLevel()) ? " · 推荐" : "")));
    }
    if (model.effort != null && !values.contains(model.effort)) { values.add(model.effort); labels.add(UiKit.safe(model.effort)); }
    choose(c, values.toArray(String[]::new), labels.toArray(String[]::new),
        model.effort == null ? "" : model.effort, v -> model.effort = v.isEmpty() ? null : v);
    if (model.manual || m == null) btn(c, "自定义思考等级", () -> input("思考等级（留空为服务默认）",
        model.effort == null ? "" : model.effort, v -> { model.effort = v.isBlank() ? null : v.trim(); refresh(); }));
    String invalid = Protocol.selectionError(catalog, model.model, model.effort, model.manual);
    if (invalid != null) a.hint(c, invalid, CORAL);
  }
  private void manualModel(WorkflowDrafts.Codex model) {
    input("模型 ID", model.model, v -> {
      if (v.isBlank()) { warn("模型 ID 不能为空"); return; }
      model.model = v.trim(); model.manual = true; model.effort = null; refresh();
    });
  }
  private void textEngine(LinearLayout c, WorkflowDrafts.TextEngine text, String kind) {
    ui.segmented(c, new String[]{"codex","llm"}, new String[]{"CodexTask","本地模型"},
        text.engine, v -> { text.engine = v; refresh(); });
    gap(c);
    if ("codex".equals(text.engine)) codex(c, text.codex);
    else {
      List<MediaProtocol.LlmModel> ready = app().llmCatalog == null ? List.of() :
          app().llmCatalog.models().stream().filter(m -> m.ready() && m.runnable()).toList();
      if (!text.restoredModel || text.profile.isBlank()) text.profile = MediaProtocol.selectLlmModel(app().llmCatalog, text.profile);
      if (!text.profile.isBlank() && ready.stream().noneMatch(m -> m.id().equals(text.profile))) a.hint(c, "原模型尚未就绪：" + UiKit.safe(text.profile), CORAL);
      if (ready.isEmpty()) a.hint(c, "尚无已就绪模型，请配置本地模型连接并刷新。", CORAL);
      else {
        choose(c, ready.stream().map(MediaProtocol.LlmModel::id).toArray(String[]::new),
            ready.stream().map(m -> UiKit.safe(m.id()) + " · " + MediaProtocol.gpuLabel(m)).toArray(String[]::new), text.profile, v -> text.profile = v);
      }
      btn(c, app().refreshingLlm ? "正在刷新…" : "刷新本地模型", () -> app().refreshLlmModels(true));
      gap(c);
      a.eyebrow(c, "MAX TOKENS / 生成长度");
      choices(c, new String[]{"512","1024","2048","4096","8192","16384"}, "" + text.maxTokens, v -> text.maxTokens = Integer.parseInt(v));
      ui.check(c, "深度思考", text.thinking, v -> { text.thinking = v; refresh(); });
      if (MediaProtocol.showThinkingWarning(text.profile, text.thinking)) a.hint(c, MediaProtocol.THINKING_WARNING, AMBER);
    }
    btn(c, text.showSystem ? "收起系统提示词" : "系统提示词（默认使用内置专业版）+", () -> {
      text.showSystem = !text.showSystem; refresh();
    });
    if (text.showSystem) {
      ui.edit(c, UiKit.safe(text.systemPrompt), "自定义系统提示词（留空使用内置专业版）", true,
          v -> text.systemPrompt = v).setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(20000)});
      btn(c, "预览当前系统提示词", () -> UiKit.showModal(new AlertDialog.Builder(a)
          .setTitle("当前系统提示词").setMessage(UiKit.safe(text.effectiveSystem(kind))).setPositiveButton("关闭", null)));
      btn(c, "恢复内置默认", () -> { text.systemPrompt = ""; refresh(); });
      if (!"ip".equals(kind)) a.hint(c, "两阶段模式的规划使用内置大纲提示词；自定义提示词作用于最终分镜。", MUTED);
    }
  }
  private void twoStageControls(LinearLayout c, WorkflowDrafts.TextEngine text, int seconds, int count) {
    ui.check(c, "长剧本两阶段连贯规划（先圣经大纲再分镜）", text.twoStage, v -> { text.twoStage = v; refresh(); });
    boolean longScript = shouldUseTwoStage(seconds, count);
    a.hint(c, "当前共 " + planShotFrames(seconds, count).size() + " 镜 · " +
        (longScript && text.twoStage ? "将先规划全局圣经与分幕大纲，再展开逐镜分镜" :
            longScript ? "直接生成逐镜分镜" : "短剧本直接生成（≥60 秒或 ≥8 镜时自动两阶段）"), MUTED);
  }
  private boolean validText(WorkflowDrafts.TextEngine text) {
    try { Protocol.normalizedInstructions(text.systemPrompt); }
    catch (IllegalArgumentException e) { warn(e.getMessage()); return false; }
    if ("codex".equals(text.engine)) {
      String invalid = Protocol.selectionError(app().catalog, text.codex.model, text.codex.effort, text.codex.manual);
      if (invalid != null) { warn(invalid); return false; }
      return true;
    }
    if (app().llmCatalog == null || app().llmCatalog.models().stream().noneMatch(
        m -> m.id().equals(text.profile) && m.ready() && m.runnable())) {
      warn("请选择已就绪的本地模型"); return false;
    }
    return true;
  }
  boolean canStart() {
    if (busy() || app().active != null || app().submitting || app().importing || app().preview) {
      warn("请退出预览并等待当前工作结束"); return false;
    }
    return true;
  }
  /** Keep both text engines on the same task-specific system prompt. Only Codex accepts images. */
  private void submitText(String label, String prompt, String system, WorkflowDrafts.TextEngine config,
      WorkflowHistory.Snapshot draft, List<PrismApp.InputImage> images, Consumer<PrismApp.Job> done) {
    if ("codex".equals(config.engine))
      app().submitWorkflowCodexText(label, prompt, config.codex.model, config.codex.effort, system, images, draft, done);
    else app().submitWorkflowLocalLlm(label, config.profile, prompt, config.maxTokens, system, config.thinking, draft, done);
  }
  private static boolean validTextResult(PrismApp.Job job) {
    return job != null && "completed".equals(job.status) && !job.result.optString("text").isBlank();
  }
  private void generateText(String label, String prompt, String kind, WorkflowDrafts.TextEngine config,
      WorkflowHistory.Snapshot draft, Consumer<PrismApp.Job> done) {
    WorkflowDrafts.TextEngine snapshot = config.copy();
    d().working = true; refresh();
    submitText(label, prompt, snapshot.effectiveSystem(kind), snapshot, draft, List.of(), job -> {
      d().working = false;
      if (!validTextResult(job)) warn("文字生成未完成，可在任务页查看状态");
      else done.accept(job);
      refresh();
    });
  }

  private void finishScriptRun(WorkflowDrafts.ScriptRun run, List<File> temp, String message) {
    temp.forEach(File::delete);
    if (d().scriptRun != run) return;
    d().scriptRun = null; d().working = false;
    if (message != null) warn(message);
    refresh();
  }
  private boolean continueScriptRun(WorkflowDrafts.ScriptRun run, List<File> temp, Supplier<Boolean> current) {
    if (run.stopped || d().scriptRun != run) {
      finishScriptRun(run, temp, "已停止后续生成，当前任务结果保留在历史中"); return false;
    }
    if (!current.get()) {
      finishScriptRun(run, temp, "创作草稿已修改，本次结果保留在任务历史中"); return false;
    }
    return true;
  }
  private void generateScriptWorkflow(String label, ScriptInput input, WorkflowDrafts.TextEngine text,
      WorkflowHistory.Snapshot originalDraft, ScriptOutline outline, Consumer<ScriptOutline> planned,
      Supplier<Boolean> current, BiConsumer<String,ParsedScript> completed) {
    if (input.characters().size() > 8 || input.characters().stream().anyMatch(c -> c.name().isBlank())) {
      warn("请填写参考角色名称，最多八个参考槽位"); return;
    }
    WorkflowDrafts.TextEngine config = text.copy();
    WorkflowDrafts.ScriptRun run = new WorkflowDrafts.ScriptRun();
    d().scriptRun = run; d().working = true; refresh();
    // Prepare once, and reuse the same prepared files for both stages. Local LLM
    // never receives attachments; its draft-only originals are retained locally.
    if (!"codex".equals(config.engine) || input.characters().stream().noneMatch(c -> c.image() != null)) {
      startScriptStages(label, input, config, originalDraft, outline, planned, current, completed, run, List.of(), List.of()); return;
    }
    PrismApp app = app();
    String endpoint = app.base;
    app.io.execute(() -> {
      List<File> temp = new ArrayList<>();
      List<PrismApp.InputImage> images = new ArrayList<>();
      try {
        for (int i = 0; i < input.characters().size(); i++) {
          DirectorCharacter c = input.characters().get(i);
          if (c.image() == null) continue;
          File dest = File.createTempFile("script-reference-", ".jpg", app.getCacheDir()); temp.add(dest);
          MediaProcessor.prepareImageForMedia(app, c.image(), MediaProcessor.MEDIA_PIXELS, MediaProcessor.MEDIA_EDGE, dest);
          if (dest.length() > 5L * 1024 * 1024)
            MediaProcessor.prepareImageForMedia(app, c.image(), 1_000_000, 1536, dest);
          if (dest.length() <= 0 || dest.length() > 5L * 1024 * 1024) throw new IOException("参考图片尺寸超限");
          images.add(new PrismApp.InputImage(dest, scriptReferenceName(i + 1, c.name()), "image/jpeg", (int)dest.length()));
        }
        WorkflowHistory.Snapshot draft = WorkflowHistory.grounded(originalDraft, images);
        app.main.post(() -> {
          if (!Objects.equals(endpoint, app.base)) {
            finishScriptRun(run, temp, "连接设置已变化，请重新提交"); return;
          }
          startScriptStages(label, input, config, draft, outline, planned, current, completed, run, temp, images);
        });
      } catch (Exception e) {
        app.main.post(() -> finishScriptRun(run, temp, "角色参考图片准备失败，请检查图片与存储空间"));
      }
    });
  }
  /** Build the actual first request, including the saved outline on a direct Stage 2 entry. */
  record ScriptStage(String label, String progress, String prompt, String system, WorkflowHistory.Snapshot draft,
      ScriptOutline outline, boolean planning) {}
  static ScriptStage firstScriptStage(String label, ScriptInput input, WorkflowDrafts.TextEngine config,
      WorkflowHistory.Snapshot draft, ScriptOutline outline) throws JSONException {
    if (outline == null && config.twoStage && shouldUseTwoStage(input.seconds(), input.count()))
      return new ScriptStage("剧本规划", "阶段 1 / 2 · 剧本规划", input.outlinePrompt(),
          scriptOutlineSystemPrompt(), draft, null, true);
    return expansionStage(label, input, config, draft, outline);
  }
  private static ScriptStage expansionStage(String label, ScriptInput input, WorkflowDrafts.TextEngine config,
      WorkflowHistory.Snapshot draft, ScriptOutline outline) throws JSONException {
    return new ScriptStage(label, outline == null ? label : "阶段 2 / 2 · " + label,
        input.prompt(outline), config.effectiveSystem(input.kind()),
        outline == null ? draft : WorkflowHistory.withOutline(draft, outline), outline, false);
  }
  private void startScriptStages(String label, ScriptInput input, WorkflowDrafts.TextEngine config,
      WorkflowHistory.Snapshot draft, ScriptOutline outline, Consumer<ScriptOutline> planned,
      Supplier<Boolean> current, BiConsumer<String,ParsedScript> completed,
      WorkflowDrafts.ScriptRun run, List<File> temp, List<PrismApp.InputImage> images) {
    if (!continueScriptRun(run, temp, current)) return;
    try {
      ScriptStage stage = firstScriptStage(label, input, config, draft, outline);
      if (!stage.planning()) {
        expandScriptStage(stage, input, config, current, completed, run, temp, images); return;
      }
      run.stage = stage.progress(); refresh();
      submitText(stage.label(), stage.prompt(), stage.system(), config, stage.draft(), images, job -> {
        ScriptOutline result = validTextResult(job) ? parseScriptOutline(job.result.optString("text")) : null;
        // Retain a successful plan before starting Stage 2 (even if the user stopped).
        if (result != null && d().scriptRun == run) planned.accept(result);
        if (!continueScriptRun(run, temp, current)) return;
        if (result == null) { finishScriptRun(run, temp, "剧本规划未完成，可在任务页查看状态"); return; }
        try {
          expandScriptStage(expansionStage(label, input, config, draft, result), input, config,
              current, completed, run, temp, images);
        } catch (JSONException e) { finishScriptRun(run, temp, "剧本规划草稿整理失败"); }
      });
    } catch (JSONException e) { finishScriptRun(run, temp, "剧本规划草稿整理失败"); }
  }
  private void expandScriptStage(ScriptStage stage, ScriptInput input, WorkflowDrafts.TextEngine config,
      Supplier<Boolean> current, BiConsumer<String,ParsedScript> completed,
      WorkflowDrafts.ScriptRun run, List<File> temp, List<PrismApp.InputImage> images) {
    if (!continueScriptRun(run, temp, current)) return;
    run.stage = stage.progress(); refresh();
    submitText(stage.label(), stage.prompt(), stage.system(), config, stage.draft(), images, job -> {
      if (!continueScriptRun(run, temp, current)) return;
      if (!validTextResult(job)) { finishScriptRun(run, temp, stage.label() + "未完成，可在任务页查看状态"); return; }
      String raw = WorkflowProtocol.safe(job.result.optString("text"));
      ParsedScript parsed = parseGeneratedScript(raw, input.characters(), input.seconds(), stage.outline());
      if (parsed.shots().isEmpty()) { finishScriptRun(run, temp, "未生成有效分镜，请查看任务结果"); return; }
      // Release the workflow lock before auto-chaining into Kids video.
      finishScriptRun(run, temp, null);
      completed.accept(raw, parsed); refresh();
    });
  }
  private void duration(LinearLayout c, int seconds, Consumer<Integer> set) {
    a.eyebrow(c, "DURATION / 目标时长");
    choose(c, new String[]{"5","10","20","30","60","180","300","600"}, new String[]{"5 秒","10 秒","20 秒","30 秒","1 分钟","3 分钟","5 分钟","10 分钟"},
        "" + seconds, v -> set.accept(Integer.parseInt(v)));
    customNumber(c, "自定义时长（5–600 秒）", seconds, 5, MAX_DIRECTOR_SECONDS, set);
  }
  private void shotCount(LinearLayout c,int count,Consumer<Integer> set) {
    a.eyebrow(c, "SHOT COUNT / 镜头数");
    choose(c,new String[]{"0","1","2","3","4","6","10","20","40","60"},new String[]{"自动","1","2","3","4","6","10","20","40","60"},
        ""+count,v->set.accept(Integer.parseInt(v)));
    customNumber(c,"自定义镜头数（1–120，0 自动）",count,0,MAX_DIRECTOR_SHOTS,set);
  }
  private void customNumber(LinearLayout c, String label, int value, int min, int max, Consumer<Integer> set) {
    a.eyebrow(c, label);
    ui.edit(c, Integer.toString(value), label, false, v -> {
      try { int n = Integer.parseInt(v); if (n >= min && n <= max) set.accept(n); } catch (NumberFormatException ignored) {}
    }).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
  }
  private void dimensions(LinearLayout c, WorkflowDrafts.Video v) {
    choices(c, new String[]{"832×480","480×832","512×320","768×896"}, v.width + "×" + v.height, value -> {
      String[] wh = value.split("×"); v.width = Integer.parseInt(wh[0]); v.height = Integer.parseInt(wh[1]);
    });
    a.hint(c, "832×480 推荐动画横屏 · 480×832 竖屏", MUTED);
  }
  private void upscale(LinearLayout c, boolean enabled, String mode, Consumer<Boolean> set, Consumer<String> setMode, boolean video) {
    ui.check(c, "生成后自动超清", enabled, v -> { set.accept(v); refresh(); });
    if (enabled) choose(c, new String[]{"restore","alternate","fast"}, new String[]{"SeedVR2","RealESRGAN","2× SPAN"},
        mode, setMode);
    if (video) a.hint(c, "全长度视频均按所选模型多卡并行超清，自动调用空闲 GPU 并保留原音轨。", MUTED);
  }
  private void videoModel(LinearLayout c, WorkflowDrafts.Video v, boolean hasReferences) {
    a.eyebrow(c, "视频底模 / Video Model");
    MediaProtocol.MediaCatalog catalog = app().mediaCatalog;
    Map<String,String> routes = catalog == null ? Map.of() : catalog.routes().getOrDefault("director", Map.of());
    boolean eros = catalog == null || routes.containsKey("h3md_eros") || routes.containsKey("h3md_ref_eros");
    choose(c, eros ? new String[]{"h3","h3_eros"} : new String[]{"h3"},
        eros ? new String[]{"H3 原版 (4步)","H3 Eros Max (8步)"} : new String[]{"H3 原版 (4步)"},
        v.videoModel, model -> { v.videoModel = model; refresh(); });
    if (!eros) a.hint(c, "此目录暂不支持 H3 Eros Max" +
        ("h3_eros".equals(v.videoModel) ? "（历史底模已保留，请确认或切换）" : ""), MUTED);
    String profile = (hasReferences ? "h3md_ref" : "h3md") + ("h3_eros".equals(v.videoModel) ? "_eros" : "");
    H3LoraControls.render(a, c, v.loras, "H3 LoRA 挂载", MediaProtocol.loraTaskContext("director", profile));
  }
  private void video(LinearLayout c, WorkflowDrafts.Video v, boolean hasReferences) {
    videoModel(c, v, hasReferences);
    dimensions(c, v); gap(c);
    upscale(c, v.upscaleEnabled, v.upscaleMode, b -> v.upscaleEnabled = b, m -> v.upscaleMode = m, true);
  }
  private void input(String title, String initial, Consumer<String> done) {
    LinearLayout body = a.vertical(); a.pad(body, 20);
    EditText edit = ui.edit(body, UiKit.safe(initial), title, false, v -> {});
    UiKit.showModal(new AlertDialog.Builder(a).setTitle(title).setView(body).setNegativeButton("取消", null)
        .setPositiveButton("确认", (dialog, which) -> done.accept(edit.getText().toString())));
  }
  private void confirm(String title, Runnable action) {
    UiKit.showModal(new AlertDialog.Builder(a).setTitle(title).setNegativeButton("取消", null)
        .setPositiveButton("确认", (dialog, i) -> action.run()));
  }
  private void imageSource(Consumer<File> receiver) {
    if (busy()) { warn("请等待当前素材操作结束"); return; }
    UiKit.showModal(new AlertDialog.Builder(a).setTitle("选择角色图片").setItems(new String[]{"相册 / 文件","实时拍照"},
        (dialog, index) -> a.inputsUi.workflowImage(index == 1, receiver)).setNegativeButton("取消", null));
  }
  private void thumb(LinearLayout c, File image) {
    if (image != null && image.isFile())
      c.addView(a.imageView(image, 240), new LinearLayout.LayoutParams(-1, a.dp(148)));
    else a.hint(c, "尚无参考图片 · 导演视频前请补充图片", CORAL);
  }

  // ---- Director ----
  private void director() {
    WorkflowDrafts.Director director = d().director;
    LinearLayout chars = card("CAST / 角色列表 · 0–8 位");
    a.hint(chars, "无参考角色时使用纯文生视频；有参考图时可逐镜选择出场角色。", MUTED);
    characterCards(chars, director.characters, director.shots, true, () -> {});
    btn(chars, "批量导入角色图片", () -> addImageCharacter(director.characters, false));
    btn(chars, "实时拍照", () -> addImageCharacter(director.characters, true));
    LinearLayout scenes = card("STORYBOARD / 分镜剧本编辑 · 1–120 镜");
    shotCards(scenes, director.shots, director.characters, () -> {});
    btn(scenes, "＋ 添加镜头", () -> addShot(director.shots));
    btn(scenes, "去剧本生成自动编写", () -> {
      d().script.target = "director";
      replace(d().script.characters, director.characters);
      d().script.descriptions.clear();
      switchTo("script");
    });
    LinearLayout settings = card("OUTPUT / 画面与超清设置");
    videoModel(settings, director, !director.characters.isEmpty());
    dimensions(settings, director); gap(settings);
    ui.edit(settings, director.seed, "随机种子（可选）", false, v -> director.seed = v);
    upscale(settings, director.upscaleEnabled, director.upscaleMode, v -> director.upscaleEnabled = v,
        v -> director.upscaleMode = v, true);
    submit("开始生成导演视频", () -> {
      Long seed;
      try { seed = director.seed.isBlank() ? null : Long.valueOf(director.seed.trim()); }
      catch (NumberFormatException e) { warn("随机种子需要为整数"); return; }
      submitVideo("导演视频", director.characters, director.shots, director, seed);
    });
  }
  private void characterCards(LinearLayout c, List<DirectorCharacter> characters, List<DirectorShot> shots, boolean editImage,
      Runnable onNameChange) {
    for (int i = 0; i < characters.size(); i++) {
      DirectorCharacter character = characters.get(i);
      int index = i;
      gap(c);
      c.addView(a.mono("<Picture " + (i + 1) + ">", 13, MINT));
      if (editImage || character.image() != null) thumb(c, character.image());
      gap(c);
      ui.edit(c, UiKit.safe(character.name()), "角色名称", false, v -> {
        DirectorCharacter current = characters.get(index);
        characters.set(index, new DirectorCharacter(current.id(), v, current.image(), current.libraryId(), current.baseCharacterId()));
        onNameChange.run();
      });
      if (editImage) btn(c, "替换图片", () -> imageSource(file -> {
        int current = indexOf(characters, character.id());
        if (current >= 0) {
          DirectorCharacter old = characters.get(current);
          characters.set(current, new DirectorCharacter(old.id(), old.name(), file, null, old.baseCharacterId()));
        }
        refresh();
      }));
      btn(c, "移除角色", () -> {
        List<DirectorCharacter> before = List.copyOf(characters);
        characters.removeIf(x -> x.id().equals(character.id()));
        if (shots != null) for (int j = 0; j < shots.size(); j++) {
          DirectorShot s = shots.get(j);
          List<String> ids = s.characterIds().stream().filter(id -> !id.equals(character.id())).toList();
          shots.set(j, new DirectorShot(remapPictures(s.prompt(), before, characters), s.frames(), ids, s.transition()));
        }
        refresh();
      });
    }
  }
  private int indexOf(List<DirectorCharacter> chars, String id) {
    for (int i = 0; i < chars.size(); i++) if (chars.get(i).id().equals(id)) return i;
    return -1;
  }
  private void addImageCharacter(List<DirectorCharacter> chars, boolean camera) {
    if (busy()) { warn("请等待当前素材操作结束"); return; }
    if (chars.size() >= 8) { warn("最多添加八位角色"); return; }
    Consumer<List<WorkflowDrafts.NamedImage>> append = images -> {
      int count = Math.min(Math.max(0, 8 - chars.size()), images.size());
      for (int i = 0; i < count; i++) {
        WorkflowDrafts.NamedImage image = images.get(i);
        chars.add(new DirectorCharacter(UUID.randomUUID().toString(), image.name(chars.size() + 1), image.file(), null));
      }
      for (int i = count; i < images.size(); i++) images.get(i).file().delete();
      if (count < images.size()) warn("最多添加八位角色");
      refresh();
    };
    if (camera) a.inputsUi.workflowImage(true, file -> append.accept(List.of(new WorkflowDrafts.NamedImage(null, file))));
    else a.inputsUi.workflowImages(8 - chars.size(), append);
  }
  private void addShot(List<DirectorShot> shots) {
    if (shots.size() >= MAX_DIRECTOR_SHOTS) { warn("最多 120 个镜头"); return; }
    shots.add(new DirectorShot("", 73, List.of())); refresh();
  }
  private static int shotIndex(List<DirectorShot> shots, DirectorShot target) {
    for (int i = 0; i < shots.size(); i++) if (shots.get(i) == target) return i;
    return -1;
  }
  private void shotCards(LinearLayout c, List<DirectorShot> shots, List<DirectorCharacter> characters,
      Runnable onPromptChange) {
    int total = totalFrames(shots);
    TextView summary = a.text(String.format(Locale.ROOT, "共 %d 镜 · 原始 %,d / 14,400 帧 · 净时长 %.2f 秒（扣除连续镜 22 帧）",
        shots.size(), total, netDirectorFrames(shots) / 24.0), 14, total > MAX_DIRECTOR_FRAMES ? CORAL : MINT, true);
    a.pad(summary, 10); summary.setBackground(a.shape(BG, 14, true)); c.addView(summary);
    for (int i = 0; i < shots.size(); i++) {
      int index = i;
      DirectorShot shot = shots.get(i);
      // Keep the target bound to the current shot even if recording outlives this view.
      DirectorShot[] edited = {shot};
      gap(c);
      LinearLayout header = a.horizontal();
      TextView heading = a.mono("SHOT " + (i + 1) + " / 镜头 " + (i + 1), 11, MUTED);
      heading.setLetterSpacing(.1f);
      header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
      boolean cut = "cut".equals(shot.transition());
      TextView transition = a.pill(i == 0 ? "首镜" : cut ? "切镜" : "连续 (22帧衔接)", cut, () -> {
        if (index == 0) return;
        int position = shotIndex(shots, edited[0]);
        if (position < 0) return;
        DirectorShot current = shots.get(position);
        edited[0] = new DirectorShot(current.prompt(), current.frames(), current.characterIds(),
            "cut".equals(current.transition()) ? "continue" : "cut");
        shots.set(position, edited[0]);
        refresh();
      });
      transition.setPadding(a.dp(10), a.dp(5), a.dp(10), a.dp(5));
      transition.setMinimumHeight(a.dp(36));
      transition.setSelected(cut && i > 0);
      transition.setEnabled(i > 0);
      transition.setTooltipText(i == 0 ? "首镜无衔接" : "连续镜扣除 22 帧；切镜无重叠");
      header.addView(transition, new LinearLayout.LayoutParams(-2, -2));
      c.addView(header);
      TextView binding = a.text("", 12, 0xffffcf80, false);
      Runnable updateBinding = () -> {
        String message = bindingHint(edited[0], characters);
        binding.setText(message);
        binding.setVisibility(message.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
      };
      prompt(c, "描述动作、场景、景别与镜头运动", () -> {
        int position = shotIndex(shots, edited[0]);
        return position < 0 ? null : shots.get(position).prompt();
      }, v -> {
        int position = shotIndex(shots, edited[0]);
        if (position < 0) return;
        DirectorShot current = shots.get(position);
        edited[0] = new DirectorShot(v, current.frames(), current.characterIds(), current.transition());
        shots.set(position, edited[0]);
        updateBinding.run();
        onPromptChange.run();
      });
      List<String> frames = new ArrayList<>(List.of("39","56","73","90","124","175","243"));
      if (!frames.contains("" + shot.frames())) frames.add("" + shot.frames());
      gap(c);
      choices(c, frames.toArray(String[]::new), "" + shot.frames(), v -> {
        DirectorShot current = shots.get(index);
        edited[0] = new DirectorShot(current.prompt(), Integer.parseInt(v), current.characterIds(), current.transition());
        shots.set(index, edited[0]);
        refresh();
      });
      if (!characters.isEmpty()) {
        gap(c); a.eyebrow(c, "出场角色（可多选）");
        HorizontalScrollView strip = new HorizontalScrollView(a);
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout tags = a.horizontal();
        for (int k = 0; k < characters.size(); k++) {
          DirectorCharacter ch = characters.get(k);
          boolean selected = shot.characterIds().contains(ch.id());
          TextView chip = a.pill("<Picture " + (k + 1) + "> " + UiKit.safe(ch.name()), selected, () -> {
            DirectorShot current = shots.get(index);
            Set<String> ids = new LinkedHashSet<>(current.characterIds());
            if (!ids.add(ch.id())) ids.remove(ch.id());
            edited[0] = new DirectorShot(current.prompt(), current.frames(), List.copyOf(ids), current.transition());
            shots.set(index, edited[0]);
            refresh();
          });
          chip.setSelected(selected);
          LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2,-2);
          if (k > 0) params.leftMargin = a.dp(8);
          tags.addView(chip, params);
        }
        strip.addView(tags); c.addView(strip);
        HorizontalScrollView inserts = new HorizontalScrollView(a);
        inserts.setHorizontalScrollBarEnabled(false);
        LinearLayout insertTags = a.horizontal();
        for (int k = 0; k < characters.size(); k++) {
          DirectorCharacter ch = characters.get(k);
          String tag = pictureTag(k + 1);
          TextView chip = a.pill("+ 插入 " + tag + " " + UiKit.safe(ch.name()), false, () -> {
            DirectorShot current = shots.get(index);
            Set<String> ids = new LinkedHashSet<>(current.characterIds()); ids.add(ch.id());
            String existing = current.prompt();
            edited[0] = new DirectorShot(existing + (existing.isEmpty() || Character.isWhitespace(existing.charAt(existing.length() - 1)) ? "" : " ") + tag,
                current.frames(), List.copyOf(ids), current.transition());
            shots.set(index, edited[0]); refresh();
          });
          LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
          if (k > 0) params.leftMargin = a.dp(8);
          insertTags.addView(chip, params);
        }
        inserts.addView(insertTags); c.addView(inserts);
        c.addView(binding); updateBinding.run();
      }
      LinearLayout row = a.horizontal();
      if (i > 0) row.addView(a.pill("上移", false, () -> { Collections.swap(shots, index, index - 1); refresh(); }));
      if (i < shots.size() - 1) row.addView(a.pill("下移", false, () -> { Collections.swap(shots, index, index + 1); refresh(); }));
      row.addView(a.pill("移除", false, () -> {
        if (shots.size() == 1) { warn("至少保留一个镜头"); return; }
        shots.remove(index); refresh();
      }));
      gap(c); c.addView(row);
    }
  }
  record VideoSubmission(JSONObject job, boolean upscale, String upscaleMode) {}
  static VideoSubmission buildVideoSubmission(List<DirectorCharacter> characters, List<DirectorShot> shots,
      WorkflowDrafts.Video settings, Long seed) throws JSONException {
    return new VideoSubmission(buildDirectorJob(characters, shots, settings.width, settings.height, seed,
        settings.videoModel, settings.loras), settings.upscaleEnabled, settings.upscaleMode);
  }
  private void submitVideo(String label, List<DirectorCharacter> characters, List<DirectorShot> shots,
      WorkflowDrafts.Video settings, Long seed) {
    if (!canStart()) return;
    PrismApp app = app();
    List<DirectorCharacter> snapshot = List.copyOf(characters);
    VideoSubmission request; WorkflowHistory.Snapshot draft;
    try { request = buildVideoSubmission(snapshot, shots, settings, seed); draft = WorkflowHistory.director(d(), snapshot, settings); }
    catch (JSONException | IllegalArgumentException e) {
      warn(e instanceof IllegalArgumentException ? e.getMessage() : "请检查分镜参数"); return;
    }
    if (!app.hasToken("media")) { warn("请先配置媒体工坊连接"); return; }
    String endpoint = app.mediaBase;
    d().preparing = true; refresh();
    app.io.execute(() -> {
      Map<String, MediaPayload.Slot> slots = new LinkedHashMap<>();
      List<File> temp = new ArrayList<>();
      try {
        for (int i = 0; i < snapshot.size(); i++) {
          File dest = File.createTempFile("director-", ".jpg", app.getCacheDir());
          temp.add(dest);
          MediaProcessor.prepareImageForMedia(app, snapshot.get(i).image(), MediaProcessor.MEDIA_PIXELS, MediaProcessor.MEDIA_EDGE, dest);
          slots.put("ref" + i, new MediaPayload.Slot(dest, "image/jpeg"));
        }
        app.main.post(() -> {
          d().preparing = false;
          if (!endpoint.equals(app.mediaBase) || app.preview || app.active != null || app.submitting) {
            temp.forEach(File::delete); warn("连接或任务状态已变化，请重新提交"); refresh(); return;
          }
          d().working = true; refresh();
          app.submitWorkflowMedia(label, request.job(), slots, request.upscale(), request.upscaleMode(), draft, result -> {
            temp.forEach(File::delete); d().working = false;
            if (result != null) warn("视频已生成，可在任务页查看");
            else warn("视频生成未完成，请查看任务记录");
            refresh();
          });
        });
      } catch (Exception e) {
        temp.forEach(File::delete);
        app.main.post(() -> { d().preparing = false; warn("参考图片准备失败，请检查图片与存储空间"); refresh(); });
      }
    });
  }

  // ---- Character library: all reads and atomic mutations off the UI thread ----
  private interface LibraryAction { void run(CharacterLibrary library) throws Exception; }
  private void loadLibrary() { libraryWork(library -> {}, false); }
  private void libraryWork(LibraryAction action, boolean announce) {
    libraryWork(action, announce, null);
  }
  private void libraryWork(LibraryAction action, boolean announce, Consumer<Boolean> complete) {
    if (announce && (d().working || d().kids.batchActive)) { warn("请等待当前角色生成完成"); return; }
    if (d().libraryBusy) { if (announce) warn("素材库正在更新"); if (complete != null) complete.accept(false); return; }
    PrismApp app = app();
    d().libraryBusy = true;
    app.io.execute(() -> {
      List<String> groups = List.of();
      List<CharacterLibrary.Character> entries = List.of();
      List<DirectorCharacter> refs = new ArrayList<>();
      String error = null;
      try {
        if (app.characterLibrary == null) throw new IOException();
        CharacterLibrary library = app.characterLibrary;
        try { action.run(library); }
        catch (Exception e) { error = "素材库操作失败，请检查名称、图片或分组是否为空"; }
        groups = library.listGroups(); entries = library.list();
        for (CharacterLibrary.Character item : entries)
          refs.add(new DirectorCharacter(item.id(), item.name(), library.image(item), item.id()));
      } catch (Exception e) { error = "无法读取素材库，原有数据未修改"; }
      List<String> g = groups;
      List<CharacterLibrary.Character> items = entries;
      String failure = error;
      app.main.post(() -> {
        d().libraryBusy = false; d().libraryLoaded = true;
        d().groups = g; d().libraryEntries = items; d().libraryCharacters = List.copyOf(refs);
        // A replaced library file is removed atomically. Keep linked drafts usable while
        // preserving any name edits made in those drafts.
        updateLibraryLinks(d().director.characters, refs);
        updateLibraryLinks(d().script.characters, refs);
        updateLibraryLinks(d().kids.temporary, refs);
        List<DirectorCharacter> generated = new ArrayList<>(d().script.generatedCharacters);
        updateLibraryLinks(generated, refs);
        d().script.generatedCharacters = List.copyOf(generated);
        Set<String> available = new HashSet<>();
        for (DirectorCharacter ch : refs) available.add(ch.id());
        for (DirectorCharacter ch : d().kids.temporary) available.add(ch.id());
        if (d().kids.selectedIds.retainAll(available)) {
          // Selection changes invalidate the model's reference numbering.
          d().kids.clearShots();
        }
        if (d().kids.group.isBlank()) d().kids.group = g.isEmpty() ? "" : g.get(0);
        if (d().kids.ipName.isBlank()) d().kids.ipName = d().kids.group;
        if (failure != null) warn(failure);
        else if (announce) warn("角色素材库已更新");
        refresh();
        if (complete != null) complete.accept(failure == null);
      });
    });
  }
  private static void updateLibraryLinks(List<DirectorCharacter> draft, List<DirectorCharacter> refs) {
    for (int i = 0; i < draft.size(); i++) {
      DirectorCharacter old = draft.get(i);
      for (DirectorCharacter ref : refs) if (Objects.equals(old.libraryId(), ref.id()) || old.id().startsWith("legacy-cast-") && old.name().equalsIgnoreCase(ref.name())) {
        draft.set(i, new DirectorCharacter(old.id(), old.name(), ref.image(), ref.id(), old.baseCharacterId()));
        break;
      }
    }
  }
  private void pickLibrary(List<DirectorCharacter> target, boolean requireImage) {
    if (app().characterLibraryLoading) { warn("正在读取素材库，请稍后选取"); return; }
    if (app().characterLibrary == null) { warn("素材库无法打开，原有数据已保留"); return; }
    if (!d().libraryLoaded) {
      loadLibrary(); warn("正在读取素材库，请稍后再次选取"); return;
    }
    List<DirectorCharacter> options = d().libraryCharacters;
    if (options.isEmpty()) { warn("素材库暂无角色，请在小朋友模式中创建"); return; }
    String[] names = new String[options.size()];
    boolean[] checked = new boolean[options.size()];
    for (int i = 0; i < options.size(); i++) {
      names[i] = UiKit.safe(d().libraryEntries.get(i).group() + " · " + options.get(i).name());
      checked[i] = indexOf(target, options.get(i).id()) >= 0;
    }
    UiKit.showModal(new AlertDialog.Builder(a).setTitle("从素材库选取（最多八位）")
        .setMultiChoiceItems(names, checked, (dialog, i, selected) -> checked[i] = selected)
        .setNegativeButton("取消", null).setPositiveButton("添加", (dialog, index) -> {
          for (int i = 0; i < checked.length; i++) {
            DirectorCharacter ch = options.get(i);
            if (checked[i] && indexOf(target, ch.id()) < 0) {
              if (target.size() >= 8) { warn("最多八位角色"); break; }
              if (!requireImage || ch.image() != null) target.add(ch);
            }
          }
          refresh();
        }));
  }
  private void kids() {
    WorkflowDrafts.Kids k = d().kids;
    gap(a.content);
    ui.segmented(a.content, new String[]{"library","story"}, new String[]{"角色素材库","故事成片"},
        k.tab, v -> { k.tab = v; refresh(); });
    if ("library".equals(k.tab)) library(k); else story(k);
  }
  private void library(WorkflowDrafts.Kids k) {
    LinearLayout groups = card("IP GROUPS / IP 分组");
    if (app().characterLibrary == null) {
      a.hint(groups, app().characterLibraryLoading ? "正在读取素材库…" : "素材库无法打开，已保留原数据。",
          app().characterLibraryLoading ? MUTED : CORAL);
      return;
    }
    if (d().groups.isEmpty()) a.hint(groups, d().libraryBusy ? "正在读取…" : "新建一个 IP 分组，收集同一系列的角色。", MUTED);
    else choose(groups, d().groups.toArray(String[]::new),
        d().groups.stream().map(UiKit::safe).toArray(String[]::new), k.group, v -> selectIp(k, v));
    btn(groups, "＋ 新建 IP 分组", () -> input("IP 分组名称", "", name -> {
      if (name.isBlank()) { warn("分组名称不能为空"); return; }
      selectIp(k, name.trim());
      libraryWork(lib -> lib.addGroup(name), true);
    }));
    if (!k.group.isEmpty()) btn(groups, "删除空分组", () -> {
      String group = k.group;
      confirm("删除分组「" + UiKit.safe(group) + "」？", () -> libraryWork(lib -> lib.deleteGroup(group), true));
    });
    if (k.batchActive) {
      LinearLayout status = card("正在批量生成 " + Math.min(k.batchDone + k.batchFailed + 1, k.batchTotal) + " / " + k.batchTotal + " · " + k.batchCurrent);
      a.hint(status, k.batchGroup + "（已完成 " + k.batchDone + "，失败 " + k.batchFailed + "）", MINT);
      btn(status, k.batchCancel ? "正在等待当前角色完成" : "停止剩余队列", () -> { k.batchCancel = true; refresh(); });
    } else if (k.batchTotal > 0) a.hint(groups, (k.batchCancel ? "已停止剩余队列" : "批量生成结束")
        + " · 完成 " + k.batchDone + " / " + k.batchTotal + "，失败 " + k.batchFailed, MINT);

    LinearLayout discovery = card("按 IP 自动生成主要角色");
    ui.edit(discovery, UiKit.safe(k.ipName), "IP 名称（如 汪汪队、小马宝莉）", false, v -> k.ipName = v);
    gap(discovery); ui.edit(discovery, UiKit.safe(k.ipNotes), "补充要求（可选）", true, v -> k.ipNotes = v);
    gap(discovery); a.eyebrow(discovery, "角色数量");
    choose(discovery, new String[]{"4","6","8","0"}, new String[]{"4 位","6 位（推荐）","8 位","自动"},
        "" + k.ipCount, v -> k.ipCount = Integer.parseInt(v));
    gap(discovery); a.eyebrow(discovery, "生图形态");
    choose(discovery, new String[]{"single","turnaround","expressions"}, new String[]{"标准全身设定图","多角度三视图","多角度 + 多表情图鉴（推荐）"},
        k.sheetStyle, v -> k.sheetStyle = v);
    gap(discovery); a.eyebrow(discovery, "角色发现引擎"); textEngine(discovery, k.discoverText, "ip");
    a.hint(discovery, "自动整理仅生成可编辑清单；一键批量生图使用下方图像引擎与超清设置。", MUTED);
    btn(discovery, "自动整理主要角色", () -> discoverIp(k, false));
    ui.submit(discovery, "一键整理并批量生图", () -> discoverIp(k, true), busy());
    if (!k.roster.isEmpty()) {
      long selected = k.roster.stream().filter(c -> c.selected).count();
      LinearLayout roster = card("已整理 " + k.roster.size() + " 位主要角色 · 已勾选 " + selected + " 位");
      a.hint(roster, "清单 IP：" + (k.rosterIp.isBlank() ? k.ipName : k.rosterIp) + (k.rosterStyle.isBlank() ? "" : " · " + k.rosterStyle), MUTED);
      btn(roster, "全选", () -> { k.roster.forEach(c -> c.selected = true); refresh(); });
      btn(roster, "取消全选", () -> { k.roster.forEach(c -> c.selected = false); refresh(); });
      btn(roster, "+ 补充一位", () -> addIpCandidate(k));
      btn(roster, "清空清单", () -> { k.roster.clear(); k.rosterStyle = ""; refresh(); });
      for (IpCandidate c : k.roster) {
        gap(roster);
        ui.check(roster, "选中 " + UiKit.safe(c.name), c.selected, v -> { c.selected = v; refresh(); });
        ui.edit(roster, UiKit.safe(c.name), "角色名称", false, v -> c.name = v);
        if (!c.role.isBlank()) a.hint(roster, UiKit.safe(c.role), MINT);
        ui.edit(roster, UiKit.safe(c.appearance), "外观描述", true, v -> c.appearance = v);
        btn(roster, "仅生成这位", () -> startBatch(k, List.of(c), rosterGroup(k), k.ipNotes, k.imageSettings()));
        btn(roster, "移除", () -> { k.roster.remove(c); refresh(); });
      }
    } else btn(discovery, "+ 补充一位", () -> addIpCandidate(k));
    imageSettings(k);
    long count = k.roster.stream().filter(c -> c.selected).count();
    if (count > 0) submit("一键生成已选角色（" + count + " 位）",
        () -> startBatch(k, k.roster.stream().filter(c -> c.selected).toList(), rosterGroup(k), k.ipNotes, k.imageSettings()));
    LinearLayout manual = card("手动添加单个角色 +");
    btn(manual, k.manualOpen ? "收起手动添加" : "展开手动添加", () -> { k.manualOpen = !k.manualOpen; refresh(); });
    if (k.manualOpen) {
      ui.edit(manual, UiKit.safe(k.characterName), "角色名称", false, v -> k.characterName = v);
      gap(manual); prompt(manual, "外观描述：轮廓、配色、服装与标志特征", () -> k.appearance, v -> k.appearance = v);
      a.hint(manual, "使用上方生图形态与引擎设置，保存到当前 IP 分组。", MUTED);
      ui.submit(manual, "生成角色素材", () -> generateCharacter(k, null), busy());
    }
    btn(manual, "直接从相册 / 拍照导入", () -> importLibraryImages(k));
    for (CharacterLibrary.Character item : d().libraryEntries) if (item.group().equals(k.group)) {
      LinearLayout c = card(UiKit.safe(item.name()));
      DirectorCharacter ref = d().libraryCharacters.get(indexOf(d().libraryCharacters, item.id()));
      thumb(c, ref.image()); gap(c);
      a.hint(c, switch (item.sourceEngine()) { case "codex" -> "CodexTask"; case "media" -> "本地生图"; default -> "相册导入"; }, MINT);
      String snippet = item.prompt().length() > 140 ? item.prompt().substring(0, 140) + "…" : item.prompt();
      a.hint(c, snippet, MUTED);
      btn(c, "编辑 / 改名", () -> editLibrary(item));
      btn(c, "重新生成", () -> {
        if (!canStart()) return;
        k.characterName = item.name(); k.appearance = item.prompt();
        generateCharacter(k, item);
      });
      btn(c, "多角度 / 表情", () -> expandCharacter(k, item, ref.image()));
      btn(c, "换图（相册 / 拍照）", () -> imageSource(file -> libraryWork(lib -> {
        try { lib.replaceImage(item.id(), file, "import"); } finally { file.delete(); }
      }, true)));
      btn(c, "删除角色", () -> confirm("删除「" + UiKit.safe(item.name()) + "」及本地素材？",
          () -> libraryWork(lib -> lib.delete(item.id()), true)));
    }
  }
  private void importLibraryImages(WorkflowDrafts.Kids k) {
    if (!canStart()) return;
    String group = k.ipName.isBlank() ? k.group : k.ipName.trim();
    if (group.isBlank()) { warn("请输入 IP 名称或选择分组"); return; }
    String name = k.characterName.trim(), notes = k.appearance;
    Consumer<List<WorkflowDrafts.NamedImage>> save = images -> {
      if (!canStart()) { images.forEach(image -> image.file().delete()); return; }
      k.group = group;
      libraryWork(lib -> {
        int number = lib.list(group).size() + 1;
        boolean single = images.size() == 1;
        int failures = 0;
        for (WorkflowDrafts.NamedImage image : images) {
          try {
            lib.add(group, single && !name.isBlank() ? name : image.name(number),
                single ? notes : "", image.file(), "import");
            number++;
          } catch (Exception e) { failures++; }
        }
        if (failures > 0) throw new IOException("部分角色未能收录");
      }, true, ok -> images.forEach(image -> image.file().delete()));
    };
    UiKit.showModal(new AlertDialog.Builder(a).setTitle("导入角色图片")
        .setItems(new String[]{"相册 / 文件多选","实时拍照"}, (dialog, index) -> {
          if (index == 0) a.inputsUi.workflowImages(Integer.MAX_VALUE, save);
          else a.inputsUi.workflowImage(true, file -> save.accept(List.of(new WorkflowDrafts.NamedImage(null, file))));
        }).setNegativeButton("取消", null));
  }
  private void imageSettings(WorkflowDrafts.Kids k) {
    LinearLayout form = card("图像引擎与超清设置");
    gap(form);
    ui.segmented(form, new String[]{"codex","media"}, new String[]{"CodexTask","本地图像模型"}, k.imageEngine,
        v -> { k.imageEngine = v; refresh(); });
    gap(form);
    if ("codex".equals(k.imageEngine)) {
      codex(form, k.imageCodex); gap(form);
      a.eyebrow(form, "图片尺寸与质量");
      choices(form, new String[]{"1024x1024","1536x1024","1024x1536","auto"}, k.imageSize, v -> k.imageSize = v);
      a.hint(form, "多角度 / 表情图鉴推荐 1536x1024；标准全身图推荐 1024x1024。", MUTED);
      gap(form); choices(form, new String[]{"auto","low","medium","high"}, k.imageQuality, v -> k.imageQuality = v);
    } else {
      choose(form, new String[]{"flux","qwen","portrait"}, new String[]{"FLUX.3","Qwen 2.1","写实定妆"},
          k.imageProfile, v -> k.imageProfile = v);
      gap(form);
      choices(form, new String[]{"1024×1024","1344×768","768×896","832×480","480×832"}, k.imageWidth + "×" + k.imageHeight, v -> {
        String[] wh = v.split("×"); k.imageWidth = Integer.parseInt(wh[0]); k.imageHeight = Integer.parseInt(wh[1]);
      });
      btn(form, "自定义宽高（" + k.imageWidth + "×" + k.imageHeight + "）", () ->
          input("输入宽×高（例如 1344x768）", k.imageWidth + "x" + k.imageHeight, v -> {
            try {
              String[] wh = v.trim().split("[xX×]");
              int w = Integer.parseInt(wh[0].trim()), h = Integer.parseInt(wh[1].trim());
              if (!MediaProtocol.validDimensions(w, h)) throw new IllegalArgumentException();
              k.imageWidth = w; k.imageHeight = h; refresh();
            } catch (RuntimeException e) { warn("画面尺寸不符合要求"); }
          }));
    }
    upscale(form, k.upscaleEnabled, k.upscaleMode, b -> k.upscaleEnabled = b, v -> k.upscaleMode = v, false);
    a.hint(form, "生成完成后将自动保存到当前 IP 分组；任务记录也会保留。", MINT);
  }
  private void editLibrary(CharacterLibrary.Character item) {
    LinearLayout body = a.vertical(); a.pad(body, 20);
    EditText name = ui.edit(body, UiKit.safe(item.name()), "角色名称", false, v -> {});
    EditText description = ui.edit(body, UiKit.safe(item.prompt()), "外观描述", true, v -> {});
    UiKit.showModal(new AlertDialog.Builder(a).setTitle("编辑角色素材").setView(body).setNegativeButton("取消", null)
        .setPositiveButton("保存", (dialog, i) -> {
          String n = name.getText().toString(), p = description.getText().toString();
          libraryWork(lib -> lib.edit(item.id(), item.group(), n, p), true);
        }));
  }
  private void selectIp(WorkflowDrafts.Kids k, String group) {
    k.group = group; k.ipName = group;
    if (!group.equals(k.rosterIp)) { k.roster.clear(); k.rosterIp = ""; k.rosterStyle = ""; }
  }
  private String rosterGroup(WorkflowDrafts.Kids k) { return k.rosterIp.isBlank() ? k.ipName.trim() : k.rosterIp; }
  private void addIpCandidate(WorkflowDrafts.Kids k) {
    if (k.roster.size() >= 12) { warn("最多 12 位角色"); return; }
    if (k.roster.isEmpty()) { k.rosterIp = k.ipName.trim(); k.rosterStyle = ""; }
    k.roster.add(new IpCandidate(UUID.randomUUID().toString(), "", "", "")); refresh();
  }
  private void discoverIp(WorkflowDrafts.Kids k, boolean auto) {
    if (!canStart() || !validText(k.discoverText)) return;
    String group = k.ipName.trim(), notes = k.ipNotes;
    if (group.isBlank()) { warn("请输入 IP 名称"); return; }
    WorkflowDrafts.ImageSettings settings = k.imageSettings();
    if (auto && !validImageSettings(settings)) return;
    WorkflowHistory.Snapshot draft;
    try { draft = WorkflowHistory.discovery(k); }
    catch (JSONException e) { warn("角色发现参数有误"); return; }
    generateText("IP 角色发现", ipRosterPrompt(group, notes, k.ipCount), "ip", k.discoverText, draft, result -> {
      IpRoster roster = parseIpRoster(result.result.optString("text"));
      if (roster.characters().isEmpty()) { warn("未发现有效角色，请调整要求后重试"); return; }
      k.ipName = group; k.rosterIp = group; k.rosterStyle = roster.style(); k.roster.clear(); k.roster.addAll(roster.characters());
      if (auto) startBatch(k, k.roster, group, notes, settings);
      else warn("已整理 " + k.roster.size() + " 位主要角色，请核对清单");
    });
  }
  private boolean validImageSettings(WorkflowDrafts.ImageSettings s) {
    if ("codex".equals(s.engine())) {
      String invalid = Protocol.imageSelectionError(s.model());
      if (invalid != null) { warn(invalid); return false; }
    } else if (!MediaProtocol.validDimensions(s.width(), s.height())) { warn("画面尺寸不符合要求"); return false; }
    return true;
  }
  private void startBatch(WorkflowDrafts.Kids k, List<IpCandidate> candidates, String group, String notes, WorkflowDrafts.ImageSettings settings) {
    if (!canStart()) return;
    group = group.trim();
    if (group.isEmpty() || candidates.isEmpty() || candidates.stream().anyMatch(c -> c.name.isBlank())) {
      warn("请输入 IP 名称并选择名称完整的角色"); return;
    }
    if (!validImageSettings(settings)) return;
    k.batchGroup = group; k.batchNotes = String.join("；", java.util.stream.Stream.of(k.rosterStyle, notes).filter(v -> !v.isBlank()).toList());
    k.batchSettings = settings; k.group = group;
    k.batchQueue.clear(); for (IpCandidate c : candidates) k.batchQueue.add(c.copy());
    k.batchTotal = k.batchQueue.size(); k.batchDone = 0; k.batchFailed = 0; k.batchCurrent = "";
    k.batchActive = true; k.batchCancel = false; refresh();
    String target = group;
    libraryWork(lib -> { if (!lib.listGroups().contains(target)) lib.addGroup(target); }, false, ok -> {
      if (ok) nextBatch(k);
      else { k.batchCancel = true; finishBatch(k); }
    });
  }
  private void finishBatch(WorkflowDrafts.Kids k) {
    k.batchActive = false; k.batchQueue.clear(); k.batchCurrent = ""; k.batchSettings = null;
    warn((k.batchCancel ? "已停止剩余队列" : "批量生成结束") + " · 完成 " + k.batchDone + "，失败 " + k.batchFailed);
    refresh();
  }
  private void nextBatch(WorkflowDrafts.Kids k) {
    if (!k.batchActive) return;
    if (app().active != null || app().submitting) k.batchCancel = true;
    if (k.batchCancel || k.batchQueue.isEmpty()) { finishBatch(k); return; }
    IpCandidate c = k.batchQueue.removeFirst(); k.batchCurrent = c.name.trim();
    String notes = String.join("；", java.util.stream.Stream.of(c.appearance, c.role, k.batchNotes).filter(v -> !v.isBlank()).toList());
    submitCharacter(k.batchSettings, k.batchGroup, k.batchCurrent, notes, null, null, ok -> {
      if (ok) k.batchDone++; else k.batchFailed++;
      refresh();
      app().main.post(() -> nextBatch(k));
    });
  }
  private void generateCharacter(WorkflowDrafts.Kids k, CharacterLibrary.Character existing) {
    if (!canStart()) return;
    String group = existing == null ? (k.ipName.isBlank() ? k.group : k.ipName.trim()) : existing.group();
    if (group.isBlank() || k.characterName.isBlank()) { warn("请输入 IP 名称与角色名称"); return; }
    k.group = group;
    WorkflowDrafts.ImageSettings settings = k.imageSettings();
    String name = k.characterName.trim(), notes = k.appearance;
    Runnable generate = () -> submitCharacter(settings, group, name, notes, existing, null, ok -> {
      if (ok) warn("角色素材库已更新"); refresh();
    });
    if (d().groups.contains(group)) generate.run();
    else libraryWork(lib -> lib.addGroup(group), false, ok -> { if (ok) generate.run(); });
  }
  private void expandCharacter(WorkflowDrafts.Kids k, CharacterLibrary.Character item, File reference) {
    if (!canStart()) return;
    LinearLayout body = a.vertical(); a.pad(body, 20);
    String[] sheet = {"expressions"}; boolean[] replace = {false};
    RadioGroup styles = new RadioGroup(a);
    RadioButton expressions = new RadioButton(a), turnaround = new RadioButton(a);
    expressions.setId(android.view.View.generateViewId()); expressions.setText("多角度 + 多表情图鉴（推荐）");
    turnaround.setId(android.view.View.generateViewId()); turnaround.setText("多角度三视图");
    styles.addView(expressions); styles.addView(turnaround); styles.check(expressions.getId());
    styles.setOnCheckedChangeListener((g, id) -> sheet[0] = id == turnaround.getId() ? "turnaround" : "expressions");
    body.addView(styles);
    RadioGroup saves = new RadioGroup(a);
    RadioButton newItem = new RadioButton(a), replaceItem = new RadioButton(a);
    newItem.setId(android.view.View.generateViewId()); newItem.setText("另存为新角色素材");
    replaceItem.setId(android.view.View.generateViewId()); replaceItem.setText("覆盖替换原图");
    saves.addView(newItem); saves.addView(replaceItem); saves.check(newItem.getId());
    saves.setOnCheckedChangeListener((g, id) -> replace[0] = id == replaceItem.getId());
    body.addView(saves);
    a.hint(body, "使用当前图像引擎和超清设置，参考原始图片以保持角色一致。", MUTED);
    UiKit.showModal(new AlertDialog.Builder(a).setTitle("多角度 / 表情").setView(body).setNegativeButton("取消", null)
        .setPositiveButton("生成", (dialog, i) -> {
          if (!canStart()) return;
          String name = replace[0] ? item.name() : item.name() + " · " + ("expressions".equals(sheet[0]) ? "多表情" : "三视图");
          submitCharacter(k.imageSettings().withSheetStyle(sheet[0]), item.group(), name, item.prompt(),
              replace[0] ? item : null, reference, ok -> { if (ok) warn("角色素材库已更新"); refresh(); });
        }));
  }
  private void submitCharacter(WorkflowDrafts.ImageSettings s, String group, String name, String notes,
      CharacterLibrary.Character existing, File reference, Consumer<Boolean> complete) {
    if (!validImageSettings(s)) { complete.accept(false); return; }
    if (reference != null && !reference.isFile()) { warn("原始角色图片不存在"); complete.accept(false); return; }
    String prompt = buildIpCharacterPrompt(group, name, notes, s.sheetStyle(), reference != null, s.engine());
    WorkflowHistory.Snapshot draft;
    try { draft = WorkflowHistory.character(s, group, name, notes); }
    catch (JSONException e) { warn("角色草稿参数有误"); complete.accept(false); return; }
    d().working = true; refresh();
    Consumer<PrismApp.Job> done = job -> {
      d().working = false;
      if (job == null || job.files.stream().noneMatch(f -> "image".equals(job.artifactKind(f)))) {
        warn("角色生成未取得图片，请查看任务记录"); complete.accept(false); refresh(); return;
      }
      File image = job.files.stream().filter(f -> "image".equals(job.artifactKind(f))).findFirst().orElseThrow();
      libraryWork(lib -> {
        if (existing == null) lib.add(group, name, notes, image, s.engine());
        else lib.replaceImage(existing.id(), image, s.engine());
      }, false, complete);
      refresh();
    };
    String mime = reference == null ? "" : MediaProcessor.normalizeMime(null, reference.getName());
    if ("codex".equals(s.engine())) {
      List<PrismApp.InputImage> images = reference == null ? List.of() :
          List.of(new PrismApp.InputImage(reference, name, mime, (int)Math.min(Integer.MAX_VALUE, reference.length())));
      app().submitWorkflowCodexImage("IP 角色生成", prompt, s.model(), s.effort(), s.size(), s.quality(),
          s.upscale(), s.upscaleMode(), images, draft, done);
    } else {
      try {
        String capability = reference == null ? "text_to_image" : "image_to_image";
        String profile = reference != null && "portrait".equals(s.profile()) ? "flux" : s.profile();
        JSONObject request = new JSONObject().put("capability", capability).put("profile", profile).put("prompt", prompt);
        if (reference == null || !"qwen".equals(profile)) request.put("width", s.width()).put("height", s.height());
        app().submitWorkflowMedia("IP 角色生成", request, reference == null ? Map.of() :
            Map.of("image", new MediaPayload.Slot(reference, mime)), s.upscale(), s.upscaleMode(), draft, done);
      } catch (JSONException e) { d().working = false; warn("图片生成参数有误"); complete.accept(false); refresh(); }
    }
  }

  // ---- Kids story and script writer ----
  /** Load the library before history restoration so navigation cannot race the
   * immediate Stage 2 submission or replace its restored library references. */
  void prepareOutlineHistory(Runnable ready) {
    if (d().libraryBusy) { warn("素材库正在更新，请稍后继续"); return; }
    if (!d().libraryLoaded && app().characterLibrary != null)
      libraryWork(library -> {}, false, ok -> { if (!a.isDestroyed()) ready.run(); });
    else ready.run();
  }
  void continueStage2(ScriptOutline outline) {
    if ("kids".equals(d().tab)) expand(d().kids, false, outline);
    else generateScript(d().script, outline);
  }
  private Runnable scriptResumeControl(LinearLayout parent, Supplier<ScriptOutline> matching, Consumer<ScriptOutline> launch) {
    LinearLayout holder = a.vertical();
    parent.addView(holder);
    Runnable update = () -> {
      holder.removeAllViews();
      if (matching.get() == null) return;
      gap(holder);
      TextView resume = a.pill("基于已有规划继续阶段 2", false, () -> {
        ScriptOutline outline = matching.get();
        if (outline == null) warn("创作草稿已修改，请重新规划");
        else launch.accept(outline);
      });
      resume.setEnabled(!busy() && !app().submitting && !app().importing && app().active == null);
      holder.addView(resume);
    };
    update.run(); return update;
  }
  private void story(WorkflowDrafts.Kids k) {
    Runnable[] refreshResume = {() -> {}};
    LinearLayout cast = card("CAST / 跨 IP 角色选择（最多八位）");
    for (String group : d().groups) {
      gap(cast); a.eyebrow(cast, UiKit.safe(group));
      for (CharacterLibrary.Character item : d().libraryEntries) if (item.group().equals(group)) {
        DirectorCharacter ch = d().libraryCharacters.get(indexOf(d().libraryCharacters, item.id()));
        storyChoice(cast, k, ch.id(), ch.name(), ch.image());
      }
    }
    if (!k.temporary.isEmpty()) {
      gap(cast); a.eyebrow(cast, "从剧本导入的角色");
      for (DirectorCharacter ch : k.temporary) if (indexOf(d().libraryCharacters, ch.id()) < 0) {
        storyChoice(cast, k, ch.id(), ch.name(), ch.image());
        btn(cast, "补充 / 替换参考图", () -> imageSource(file -> {
          int index = indexOf(k.temporary, ch.id());
          if (index >= 0) { k.temporary.set(index, new DirectorCharacter(ch.id(), ch.name(), file, null, ch.baseCharacterId())); k.clearShots(); }
          refresh();
        }));
      }
    }
    if (d().libraryEntries.isEmpty() && k.temporary.isEmpty()) a.hint(cast, "可先在角色素材库中创建角色。", MUTED);
    a.hint(cast, "已选择 " + d().storyCharacters(k).size() + " 位角色", MINT);
    LinearLayout idea = card("STORY / 故事创意与时长");
    premisePrompt(idea, "例：汪汪队和小马宝莉一起去恐龙岛冒险，发现迷路的小三角龙…",
        () -> k.premise, v -> { k.premise = v; refreshResume[0].run(); }, d().storyCharacters(k));
    if (!k.shots.isEmpty()) a.hint(idea, "修改创意后，请重新生成扩展剧情以更新已有分镜。", MUTED);
    gap(idea); duration(idea, k.seconds, v -> { if (k.seconds != v) { k.seconds = v; k.clearShots(); k.text.raiseScriptTokens(v, k.shotCount); refreshResume[0].run(); } });
    shotCount(idea,k.shotCount,v->{if(k.shotCount!=v){k.shotCount=v;k.clearShots();k.text.raiseScriptTokens(k.seconds,v);refreshResume[0].run();}});
    ui.check(idea, "自动扩展剧情", k.expandStory, v -> { k.expandStory = v; refresh(); });
    if (k.expandStory) {
      LinearLayout text = card("EXPAND / 剧情扩展引擎");
      textEngine(text, k.text, "kids");
      twoStageControls(text, k.text, k.seconds, k.shotCount);
      btn(text, "生成扩展剧情", () -> expand(k, false));
      refreshResume[0] = scriptResumeControl(text, () -> WorkflowDrafts.matchingOutline(k.lastOutline, d().storyInput(k)),
          outline -> expand(k, false, outline));
    }
    if (!k.shots.isEmpty()) {
      LinearLayout preview = card("PREVIEW / 可编辑分镜");
      TextView warning = a.text("", 12, CORAL, false);
      warning.setLineSpacing(a.dp(5), 1);
      Runnable refreshWarning = () -> {
        String message = duplicateShotMessage(k.shots);
        warning.setText(message);
        warning.setVisibility(message.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
      };
      preview.addView(warning); refreshWarning.run();
      if (k.parsed != null) scriptMetadata(preview, k.parsed);
      shotCards(preview, k.shots, d().storyCharacters(k), refreshWarning);
      btn(preview, "＋ 添加镜头", () -> addShot(k.shots));
    }
    LinearLayout output = card("VIDEO / 视频设置与超清");
    video(output, k.video, !d().storyCharacters(k).isEmpty());
    ui.edit(output, k.video.seed, "随机种子（可选）", false, v -> k.video.seed = v);
    submit("一键生成小朋友故事视频", () -> {
      if (k.expandStory && k.shots.isEmpty()) expand(k, true);
      else submitKidsVideo(k, d().storyCharacters(k), storyShots(k));
    });
    btn(a.content, "导入导演模式精调", () -> {
      if (k.expandStory && k.shots.isEmpty()) { warn("请先生成扩展剧情，或关闭自动扩展"); return; }
      List<DirectorShot> shots = storyShots(k);
      if (shots.isEmpty()) { warn("请填写故事创意"); return; }
      toDirector(d().storyCharacters(k), shots, k.video);
    });
  }
  private void storyChoice(LinearLayout c, WorkflowDrafts.Kids k, String id, String name, File image) {
    LinearLayout row = a.horizontal();
    if (image != null && image.isFile()) row.addView(a.imageView(image, 100),
        new LinearLayout.LayoutParams(a.dp(56), a.dp(56)));
    LinearLayout check = a.vertical();
    row.addView(check, new LinearLayout.LayoutParams(0, -2, 1));
    ui.check(check, UiKit.safe(name), k.selectedIds.contains(id), selected -> {
      if (selected && k.selectedIds.size() >= 8) { warn("最多八位角色"); refresh(); return; }
      if (selected) k.selectedIds.add(id); else k.selectedIds.remove(id);
      k.clearShots(); refresh();
    });
    c.addView(row);
  }
  private List<DirectorShot> storyShots(WorkflowDrafts.Kids k) {
    if (!k.shots.isEmpty()) return List.copyOf(k.shots);
    if (k.premise.isBlank()) return List.of();
    List<Integer> plan = planShotFrames(k.seconds, k.shotCount);
    List<String> ids = d().storyCharacters(k).stream().map(DirectorCharacter::id).toList();
    List<DirectorShot> shots = new ArrayList<>();
    for (int i = 0; i < plan.size(); i++) shots.add(new DirectorShot(
        k.premise + "。连续故事的第 " + (i + 1) + " 镜，适合儿童的生动动画画面。", plan.get(i), ids));
    return shots;
  }
  private void submitKidsVideo(WorkflowDrafts.Kids k, List<DirectorCharacter> chars, List<DirectorShot> shots) {
    try { submitVideo("小朋友故事视频", chars, shots, k.video, k.video.seed.isBlank() ? null : Long.valueOf(k.video.seed.trim())); }
    catch (NumberFormatException e) { warn("随机种子需要为整数"); }
  }
  private void expand(WorkflowDrafts.Kids k, boolean chain) { expand(k, chain, null); }
  private void expand(WorkflowDrafts.Kids k, boolean chain, ScriptOutline outline) {
    if (!canStart() || !validText(k.text)) return;
    if (k.premise.isBlank()) { warn("请先填写故事创意"); return; }
    k.text.raiseScriptTokens(k.seconds, k.shotCount);
    ScriptInput input = d().storyInput(k);
    List<DirectorShot> previousShots = List.copyOf(k.shots);
    boolean expand = k.expandStory;
    WorkflowHistory.Snapshot draft;
    try { draft = WorkflowHistory.kids(k, input.characters(), input.descriptions()); }
    catch (JSONException e) { warn("故事草稿参数有误"); return; }
    generateScriptWorkflow("小朋友扩展剧情", input, k.text, draft, outline,
        plan -> { if (input.equals(d().storyInput(k))) k.lastOutline = new LastOutline(plan, input); },
        () -> input.equals(d().storyInput(k)) && previousShots.equals(k.shots) && expand == k.expandStory,
        (raw, parsed) -> {
          k.lastOutline = null; k.parsed = parsed; replace(k.shots, parsed.shots());
          if (chain && k.expandStory) submitKidsVideo(k, input.characters(), k.shots);
          else warn("扩展剧本已填入，可编辑分镜或导入导演模式");
        });
  }
  private void script() {
    WorkflowDrafts.Script s = d().script;
    LinearLayout mode = card("TYPE / 剧本类型");
    ui.segmented(mode, new String[]{"director","kids"}, new String[]{"通用导演剧本","小朋友扩展剧情"},
        s.target, v -> { s.target = v; refresh(); });
    LinearLayout cast = card("CAST / 出场角色");
    Runnable[] refreshNames = {() -> {}}, refreshResume = {() -> {}};
    characterCards(cast, s.characters, null, true, () -> { refreshNames[0].run(); refreshResume[0].run(); });
    for (DirectorCharacter ch : s.characters) if (ch.libraryId() == null) {
      gap(cast);
      ui.edit(cast, UiKit.safe(s.descriptions.getOrDefault(ch.id(), "")), UiKit.safe(ch.name()) + " · 外观描述", false,
          v -> { s.descriptions.put(ch.id(), v); refreshResume[0].run(); });
    }
    if ("kids".equals(s.target)) btn(cast, "从素材库选取", () -> pickLibrary(s.characters, false));
    btn(cast, "批量导入角色图片", () -> addImageCharacter(s.characters, false));
    btn(cast, "实时拍照", () -> addImageCharacter(s.characters, true));
    btn(cast, "＋ 临时角色", () -> {
      if (s.characters.size() >= 8) { warn("最多八位角色"); return; }
      input("临时角色名称", "", name -> {
        if (name.isBlank()) { warn("角色名称不能为空"); return; }
        s.characters.add(new DirectorCharacter(UUID.randomUUID().toString(), name.trim(), null, null)); refresh();
      });
    });
    LinearLayout idea = card("IDEA / 创意、风格与节奏");
    refreshNames[0] = premisePrompt(idea, "故事梗概 / 希望发生的情节", () -> s.premise, v -> { s.premise = v; refreshResume[0].run(); }, s.characters);
    gap(idea); ui.edit(idea, UiKit.safe(s.style), "风格备注（可选）", true, v -> { s.style = v; refreshResume[0].run(); });
    gap(idea); duration(idea, s.seconds, v -> { s.seconds = v; s.text.raiseScriptTokens(v, s.shotCount); refreshResume[0].run(); });
    gap(idea); shotCount(idea,s.shotCount,v -> { s.shotCount=v; s.text.raiseScriptTokens(s.seconds,v); refreshResume[0].run(); });
    twoStageControls(idea, s.text, s.seconds, s.shotCount);
    LinearLayout engine = card("ENGINE / 文字生成引擎");
    textEngine(engine, s.text, s.target);
    submit("生成详细剧本", () -> generateScript(s, null));
    refreshResume[0] = scriptResumeControl(a.content, () -> WorkflowDrafts.matchingOutline(s.lastOutline, d().scriptInput(s)),
        outline -> generateScript(s, outline));
    if (s.parsed != null) scriptResult(s);
  }
  private void generateScript(WorkflowDrafts.Script s, ScriptOutline outline) {
    if (!canStart() || !validText(s.text)) return;
    if (s.premise.isBlank()) { warn("请填写故事创意"); return; }
    s.text.raiseScriptTokens(s.seconds, s.shotCount);
    ScriptInput input = d().scriptInput(s);
    ParsedScript previous = s.parsed;
    WorkflowHistory.Snapshot draft;
    try { draft = WorkflowHistory.script(s, input.descriptions()); }
    catch (JSONException e) { warn("剧本草稿参数有误"); return; }
    generateScriptWorkflow("剧本生成", input, s.text, draft, outline,
        plan -> { if (input.equals(d().scriptInput(s))) s.lastOutline = new LastOutline(plan, input); },
        () -> input.equals(d().scriptInput(s)) && s.parsed == previous,
        (raw, parsed) -> {
          s.lastOutline = null; s.raw = raw; s.parsed = parsed;
          s.generatedCharacters = input.characters(); s.generatedDescriptions = input.descriptions();
          s.generatedPremise = input.premise(); s.generatedSeconds = input.seconds();
          warn("剧本已生成");
        });
  }
  private static String transitionLabel(DirectorShot shot) {
    return switch (shot.transition()) { case "continue" -> " · 连续"; case "cut" -> " · 切镜"; default -> ""; };
  }
  private void scriptMetadata(LinearLayout result, ParsedScript parsed) {
    if (!parsed.bibleText().isBlank()) {
      gap(result); a.eyebrow(result, "全局连续性圣经");
      Map<String,String> labels = Map.of("setting", "场景布局", "lighting_palette", "光影色调",
          "wardrobe_arc", "服装演变", "continuity_rules", "连续性约束");
      try {
        JSONObject bible = new JSONObject(parsed.bibleText());
        for (Iterator<String> it = bible.keys(); it.hasNext();) {
          String key = it.next();
          a.hint(result, labels.getOrDefault(key, key), MINT);
          result.addView(a.text(UiKit.safe(bible.optString(key)), 15, INK, false));
        }
      } catch (JSONException e) { result.addView(a.text(UiKit.safe(parsed.bibleText()), 15, INK, false)); }
    }
    if (!parsed.notes().isBlank()) {
      gap(result); a.eyebrow(result, "剧本备注");
      result.addView(a.text(UiKit.safe(parsed.notes()), 15, INK, false));
    }
    if (!parsed.assets().isEmpty()) {
      gap(result); a.eyebrow(result, "建议补充的视觉参考图");
      a.hint(result, "参考角色与场景、道具、造型共用最多 8 个槽位。", MUTED);
      for (ScriptAsset asset : parsed.assets()) {
        String type = switch (asset.type()) { case "scene" -> "场景"; case "prop" -> "道具"; case "wardrobe" -> "造型"; default -> asset.type(); };
        gap(result); a.eyebrow(result, UiKit.safe(asset.name() + (type.isBlank() ? "" : " · " + type)));
        result.addView(a.text(UiKit.safe(asset.prompt()), 15, INK, false));
        if (!asset.shots().isEmpty()) a.hint(result, "适用镜头：" + asset.shots(), MUTED);
        btn(result, "复制提示词", () -> {
          ClipboardManager copy = (ClipboardManager)a.getSystemService(Context.CLIPBOARD_SERVICE);
          copy.setPrimaryClip(ClipData.newPlainText("Prism 参考图", UiKit.safe(buildScriptAssetImagePrompt(asset.type(), asset.prompt()))));
          a.toast("已复制参考图提示词");
        });
      }
    }
  }
  private void scriptResult(WorkflowDrafts.Script s) {
    LinearLayout result = card("RESULT / 生成剧本");
    result.addView(a.text(s.parsed.title(), 22, INK, true));
    a.hint(result, (s.parsed.structured() ? "已解析结构化分镜" : "已按文本整理，请核对分镜") + " · "
        + totalFrames(s.parsed.shots()) + " 帧", MINT);
    String warning = duplicateShotMessage(s.parsed.shots());
    if (!warning.isEmpty()) a.hint(result, warning, CORAL);
    scriptMetadata(result, s.parsed);
    for (int i = 0; i < s.parsed.shots().size(); i++) {
      DirectorShot shot = s.parsed.shots().get(i);
      gap(result); a.eyebrow(result, "镜头 " + (i + 1) + " · " + shot.frames() + " 帧" + transitionLabel(shot));
      result.addView(a.text(shot.prompt(), 15, INK, false));
      List<String> names = s.generatedCharacters.stream().filter(c -> shot.characterIds().contains(c.id())).map(DirectorCharacter::name).toList();
      a.hint(result, "出场：" + (names.isEmpty() ? "无参考角色" : String.join(" / ", names)), MUTED);
    }
    TextView raw = a.text(s.raw, 13, MUTED, false); raw.setTextIsSelectable(true); raw.setVisibility(android.view.View.GONE);
    btn(result, "展开 / 收起原始文本", () -> raw.setVisibility(raw.getVisibility() == android.view.View.VISIBLE ?
        android.view.View.GONE : android.view.View.VISIBLE));
    result.addView(raw);
    btn(result, "复制到剪贴板", () -> {
      ClipboardManager copy = (ClipboardManager)a.getSystemService(Context.CLIPBOARD_SERVICE);
      copy.setPrimaryClip(ClipData.newPlainText("Prism 剧本", s.raw)); a.toast("已复制剧本");
    });
    if (!s.parsed.shots().isEmpty()) {
      btn(result, "一键导入导演模式", () -> toDirector(s.generatedCharacters, s.parsed.shots(), null));
      btn(result, "一键导入小朋友模式", () -> {
        WorkflowDrafts.Kids k = d().kids;
        replace(k.temporary, s.generatedCharacters); k.selectedIds.clear();
        for (DirectorCharacter ch : s.generatedCharacters) k.selectedIds.add(ch.id());
        replace(k.shots, s.parsed.shots()); k.parsed = s.parsed;
        k.descriptions.clear(); k.descriptions.putAll(s.generatedDescriptions); k.premise = s.generatedPremise; k.seconds = s.generatedSeconds; k.shotCount = s.parsed.shots().size();
        k.expandStory = true; k.tab = "story"; switchTo("kids");
      });
    }
  }
  private void toDirector(List<DirectorCharacter> characters, List<DirectorShot> shots, WorkflowDrafts.Video video) {
    WorkflowDrafts.Director dest = d().director;
    replace(dest.characters, characters); replace(dest.shots, shots);
    if (video != null) {
      dest.width = video.width; dest.height = video.height; dest.seed = video.seed;
      dest.upscaleEnabled = video.upscaleEnabled; dest.upscaleMode = video.upscaleMode;
      dest.videoModel = video.videoModel; replace(dest.loras, video.loras);
    }
    switchTo("director");
  }
  private static <T> void replace(List<T> target, List<T> source) {
    List<T> copy = List.copyOf(source); target.clear(); target.addAll(copy);
  }
}
