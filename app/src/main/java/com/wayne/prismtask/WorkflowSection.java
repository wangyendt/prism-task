package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import static com.wayne.prismtask.WorkflowProtocol.*;
import android.app.AlertDialog;
import android.content.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;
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
  private boolean busy() { return d().working || d().preparing || d().libraryBusy; }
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
    gap(c);
    ui.button(c, "🎙 语音转文字", () -> a.voice.open(edit, new WorkflowDrafts.Dictation(get, set)));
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
    if (!d().libraryLoaded && !d().libraryBusy && app().characterLibrary != null)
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
      new AlertDialog.Builder(a).setTitle("选择主模型").setItems(labels, (dialog, index) -> {
        Protocol.Model selected = catalog.models().get(index);
        model.model = selected.id(); model.effort = selected.defaultLevel(); model.manual = false; refresh();
      }).setNegativeButton("取消", null).show();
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
  private void textEngine(LinearLayout c, WorkflowDrafts.TextEngine text) {
    ui.segmented(c, new String[]{"codex","llm"}, new String[]{"CodexTask","本地模型"},
        text.engine, v -> { text.engine = v; refresh(); });
    gap(c);
    if ("codex".equals(text.engine)) { codex(c, text.codex); return; }
    List<MediaProtocol.LlmModel> ready = app().llmCatalog == null ? List.of() :
        app().llmCatalog.models().stream().filter(m -> m.ready() && m.runnable()).toList();
    if (ready.isEmpty()) a.hint(c, "尚无已就绪模型，请配置本地模型连接并刷新。", CORAL);
    else {
      if (text.profile.isBlank()) text.profile = ready.get(0).id();
      choose(c, ready.stream().map(MediaProtocol.LlmModel::id).toArray(String[]::new),
          ready.stream().map(m -> UiKit.safe(m.id())).toArray(String[]::new), text.profile, v -> text.profile = v);
    }
    btn(c, app().refreshingLlm ? "正在刷新…" : "刷新本地模型", () -> app().refreshLlmModels(true));
    gap(c);
    a.eyebrow(c, "MAX TOKENS / 生成长度");
    choices(c, new String[]{"1024","2048","4096"}, "" + text.maxTokens, v -> text.maxTokens = Integer.parseInt(v));
    ui.check(c, "深度思考", text.thinking, v -> text.thinking = v);
  }
  private boolean validText(WorkflowDrafts.TextEngine text) {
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
  private boolean canStart() {
    if (busy() || app().active != null || app().submitting || app().preview) {
      warn("请退出预览并等待当前工作结束"); return false;
    }
    return true;
  }
  private void generateText(String label, String prompt, WorkflowDrafts.TextEngine config, Consumer<PrismApp.Job> done) {
    d().working = true; refresh();
    Consumer<PrismApp.Job> completion = job -> {
      d().working = false;
      if (job == null) warn("文字生成未完成，可在任务页查看状态");
      else done.accept(job);
      refresh();
    };
    if ("codex".equals(config.engine)) app().submitWorkflowCodexText(label, prompt, config.codex.model, config.codex.effort, completion);
    else app().submitWorkflowLocalLlm(label, config.profile, prompt, config.maxTokens,
        "仅返回用户要求的视觉分镜 JSON，不添加其他格式或说明。", config.thinking, completion);
  }
  private void duration(LinearLayout c, int seconds, Consumer<Integer> set) {
    a.eyebrow(c, "DURATION / 目标时长");
    choose(c, new String[]{"5","10","15","20"}, new String[]{"5 秒","10 秒","15 秒","20 秒"},
        "" + seconds, v -> set.accept(Integer.parseInt(v)));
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
    if (video) a.hint(c, "超过 33 帧的视频自动采用 2× SPAN 流式超清，保留音轨。", MUTED);
  }
  private void video(LinearLayout c, WorkflowDrafts.Video v) {
    dimensions(c, v); gap(c);
    upscale(c, v.upscaleEnabled, v.upscaleMode, b -> v.upscaleEnabled = b, m -> v.upscaleMode = m, true);
  }
  private void input(String title, String initial, Consumer<String> done) {
    LinearLayout body = a.vertical(); a.pad(body, 20);
    EditText edit = ui.edit(body, UiKit.safe(initial), title, false, v -> {});
    new AlertDialog.Builder(a).setTitle(title).setView(body).setNegativeButton("取消", null)
        .setPositiveButton("确认", (dialog, which) -> done.accept(edit.getText().toString())).show();
  }
  private void confirm(String title, Runnable action) {
    new AlertDialog.Builder(a).setTitle(title).setNegativeButton("取消", null)
        .setPositiveButton("确认", (dialog, i) -> action.run()).show();
  }
  private void imageSource(Consumer<File> receiver) {
    if (busy()) { warn("请等待当前素材操作结束"); return; }
    new AlertDialog.Builder(a).setTitle("选择角色图片").setItems(new String[]{"相册 / 文件","实时拍照"},
        (dialog, index) -> a.inputsUi.workflowImage(index == 1, receiver)).setNegativeButton("取消", null).show();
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
    characterCards(chars, director.characters, director.shots, true);
    btn(chars, "从素材库选取", () -> pickLibrary(director.characters, true));
    btn(chars, "相册选图", () -> addImageCharacter(director.characters, false));
    btn(chars, "实时拍照", () -> addImageCharacter(director.characters, true));
    LinearLayout scenes = card("STORYBOARD / 分镜剧本编辑 · 1–6 镜");
    shotCards(scenes, director.shots, director.characters);
    btn(scenes, "＋ 添加镜头", () -> addShot(director.shots));
    btn(scenes, "去剧本生成自动编写", () -> {
      d().script.target = "director";
      replace(d().script.characters, director.characters);
      d().script.descriptions.clear();
      switchTo("script");
    });
    LinearLayout settings = card("OUTPUT / 画面与超清设置");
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
  private void characterCards(LinearLayout c, List<DirectorCharacter> characters, List<DirectorShot> shots, boolean editImage) {
    for (int i = 0; i < characters.size(); i++) {
      DirectorCharacter character = characters.get(i);
      int index = i;
      gap(c);
      c.addView(a.mono("<Picture " + (i + 1) + ">", 13, MINT));
      if (editImage || character.image() != null) thumb(c, character.image());
      gap(c);
      ui.edit(c, UiKit.safe(character.name()), "角色名称", false, v -> {
        DirectorCharacter current = characters.get(index);
        characters.set(index, new DirectorCharacter(current.id(), v, current.image(), current.libraryId()));
      });
      if (editImage) btn(c, "替换图片", () -> imageSource(file -> {
        int current = indexOf(characters, character.id());
        if (current >= 0) {
          DirectorCharacter old = characters.get(current);
          characters.set(current, new DirectorCharacter(old.id(), old.name(), file, null));
        }
        refresh();
      }));
      btn(c, "移除角色", () -> {
        List<DirectorCharacter> before = List.copyOf(characters);
        characters.removeIf(x -> x.id().equals(character.id()));
        if (shots != null) for (int j = 0; j < shots.size(); j++) {
          DirectorShot s = shots.get(j);
          List<String> ids = s.characterIds().stream().filter(id -> !id.equals(character.id())).toList();
          shots.set(j, new DirectorShot(remapPictures(s.prompt(), before, characters), s.frames(), ids));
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
    input("角色名称", "", name -> {
      if (name.isBlank()) { warn("请输入角色名称"); return; }
      a.inputsUi.workflowImage(camera, file -> {
        if (chars.size() < 8) chars.add(new DirectorCharacter(UUID.randomUUID().toString(), name.trim(), file, null));
        refresh();
      });
    });
  }
  private void addShot(List<DirectorShot> shots) {
    if (shots.size() >= 6) { warn("最多六个镜头"); return; }
    shots.add(new DirectorShot("", 73, List.of())); refresh();
  }
  private static int shotIndex(List<DirectorShot> shots, DirectorShot target) {
    for (int i = 0; i < shots.size(); i++) if (shots.get(i) == target) return i;
    return -1;
  }
  private void shotCards(LinearLayout c, List<DirectorShot> shots, List<DirectorCharacter> characters) {
    int total = totalFrames(shots);
    TextView summary = a.text(String.format(Locale.ROOT, "共 %d 镜 · %d / 500 帧（约 %.1f 秒）",
        shots.size(), total, total / 24d), 14, total > 500 ? CORAL : MINT, true);
    a.pad(summary, 10); summary.setBackground(a.shape(BG, 14, true)); c.addView(summary);
    for (int i = 0; i < shots.size(); i++) {
      int index = i;
      DirectorShot shot = shots.get(i);
      gap(c); a.eyebrow(c, "SHOT " + (i + 1) + " / 镜头 " + (i + 1));
      // Keep the target bound to the current shot even if recording outlives this view.
      DirectorShot[] edited = {shot};
      prompt(c, "描述动作、场景、景别与镜头运动", () -> {
        int position = shotIndex(shots, edited[0]);
        return position < 0 ? null : shots.get(position).prompt();
      }, v -> {
        int position = shotIndex(shots, edited[0]);
        if (position < 0) return;
        DirectorShot current = shots.get(position);
        edited[0] = new DirectorShot(v, current.frames(), current.characterIds());
        shots.set(position, edited[0]);
      });
      List<String> frames = new ArrayList<>(List.of("39","56","73","90","124","175","243"));
      if (!frames.contains("" + shot.frames())) frames.add("" + shot.frames());
      gap(c);
      choices(c, frames.toArray(String[]::new), "" + shot.frames(), v -> {
        DirectorShot current = shots.get(index);
        edited[0] = new DirectorShot(current.prompt(), Integer.parseInt(v), current.characterIds());
        shots.set(index, edited[0]);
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
            edited[0] = new DirectorShot(current.prompt(), current.frames(), List.copyOf(ids));
            shots.set(index, edited[0]);
            refresh();
          });
          chip.setSelected(selected);
          LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2,-2);
          if (k > 0) params.leftMargin = a.dp(8);
          tags.addView(chip, params);
        }
        strip.addView(tags); c.addView(strip);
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
  private void submitVideo(String label, List<DirectorCharacter> characters, List<DirectorShot> shots,
      WorkflowDrafts.Video settings, Long seed) {
    if (!canStart()) return;
    PrismApp app = app();
    List<DirectorCharacter> snapshot = List.copyOf(characters);
    JSONObject job;
    try { job = buildDirectorJob(snapshot, shots, settings.width, settings.height, seed); }
    catch (JSONException | IllegalArgumentException e) {
      warn(e instanceof IllegalArgumentException ? e.getMessage() : "请检查分镜参数"); return;
    }
    if (!app.hasToken("media")) { warn("请先配置媒体工坊连接"); return; }
    boolean upscale = settings.upscaleEnabled;
    String mode = totalFrames(shots) > 33 ? "fast" : settings.upscaleMode;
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
          app.submitWorkflowMedia(label, job, slots, upscale, mode, result -> {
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
    if (announce && d().working) { warn("请等待当前角色生成完成"); return; }
    if (d().libraryBusy) { if (announce) warn("素材库正在更新"); return; }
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
          d().kids.shots.clear();
        }
        if (!g.contains(d().kids.group)) d().kids.group = g.isEmpty() ? "" : g.get(0);
        if (failure != null) warn(failure);
        else if (announce) warn("角色素材库已更新");
        refresh();
      });
    });
  }
  private static void updateLibraryLinks(List<DirectorCharacter> draft, List<DirectorCharacter> refs) {
    for (int i = 0; i < draft.size(); i++) {
      DirectorCharacter old = draft.get(i);
      if (old.libraryId() == null) continue;
      for (DirectorCharacter ref : refs) if (old.libraryId().equals(ref.id())) {
        draft.set(i, new DirectorCharacter(old.id(), old.name(), ref.image(), old.libraryId()));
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
    new AlertDialog.Builder(a).setTitle("从素材库选取（最多八位）")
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
        }).show();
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
        d().groups.stream().map(UiKit::safe).toArray(String[]::new), k.group, v -> k.group = v);
    btn(groups, "＋ 新建 IP 分组", () -> input("IP 分组名称", "", name -> {
      if (name.isBlank()) { warn("分组名称不能为空"); return; }
      k.group = name.trim();
      libraryWork(lib -> lib.addGroup(name), true);
    }));
    if (!k.group.isEmpty()) btn(groups, "删除空分组", () -> {
      String group = k.group;
      confirm("删除分组「" + UiKit.safe(group) + "」？", () -> libraryWork(lib -> lib.deleteGroup(group), true));
    });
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
      btn(c, "换图（相册 / 拍照）", () -> imageSource(file -> libraryWork(lib -> {
        try { lib.replaceImage(item.id(), file, "import"); } finally { file.delete(); }
      }, true)));
      btn(c, "删除角色", () -> confirm("删除「" + UiKit.safe(item.name()) + "」及本地素材？",
          () -> libraryWork(lib -> lib.delete(item.id()), true)));
    }
    LinearLayout form = card("CHARACTER / 生成或新增角色素材");
    ui.edit(form, UiKit.safe(k.characterName), "角色名称", false, v -> k.characterName = v);
    gap(form); prompt(form, "外观描述：轮廓、配色、服装与标志特征", () -> k.appearance, v -> k.appearance = v);
    gap(form);
    ui.segmented(form, new String[]{"codex","media"}, new String[]{"CodexTask","本地图像模型"}, k.imageEngine,
        v -> { k.imageEngine = v; refresh(); });
    gap(form);
    if ("codex".equals(k.imageEngine)) {
      codex(form, k.imageCodex); gap(form);
      a.eyebrow(form, "图片尺寸与质量");
      choices(form, new String[]{"1024x1024","1536x1024","1024x1536","auto"}, k.imageSize, v -> k.imageSize = v);
      gap(form); choices(form, new String[]{"auto","low","medium","high"}, k.imageQuality, v -> k.imageQuality = v);
    } else {
      choose(form, new String[]{"flux","qwen","portrait"}, new String[]{"FLUX.3","Qwen 2.1","Portrait"},
          k.imageProfile, v -> k.imageProfile = v);
      gap(form);
      choices(form, new String[]{"1024×1024","768×896","832×480","480×832"}, k.imageWidth + "×" + k.imageHeight, v -> {
        String[] wh = v.split("×"); k.imageWidth = Integer.parseInt(wh[0]); k.imageHeight = Integer.parseInt(wh[1]);
      });
    }
    upscale(form, k.upscaleEnabled, k.upscaleMode, b -> k.upscaleEnabled = b, v -> k.upscaleMode = v, false);
    a.hint(form, "生成完成后将自动保存到当前 IP 分组；任务记录也会保留。", MINT);
    submit("生成角色素材", () -> generateCharacter(k, null));
    btn(a.content, "直接从相册 / 拍照导入", () -> {
      if (k.group.isBlank() || k.characterName.isBlank()) { warn("请选择 IP 分组并填写角色名称"); return; }
      String group = k.group, name = k.characterName, notes = k.appearance;
      imageSource(file -> libraryWork(lib -> {
        try { lib.add(group, name, notes, file, "import"); } finally { file.delete(); }
      }, true));
    });
  }
  private void editLibrary(CharacterLibrary.Character item) {
    LinearLayout body = a.vertical(); a.pad(body, 20);
    EditText name = ui.edit(body, UiKit.safe(item.name()), "角色名称", false, v -> {});
    EditText description = ui.edit(body, UiKit.safe(item.prompt()), "外观描述", true, v -> {});
    new AlertDialog.Builder(a).setTitle("编辑角色素材").setView(body).setNegativeButton("取消", null)
        .setPositiveButton("保存", (dialog, i) -> {
          String n = name.getText().toString(), p = description.getText().toString();
          libraryWork(lib -> lib.edit(item.id(), item.group(), n, p), true);
        }).show();
  }
  private void generateCharacter(WorkflowDrafts.Kids k, CharacterLibrary.Character existing) {
    if (!canStart()) return;
    String group = existing == null ? k.group : existing.group();
    String name = k.characterName.trim(), notes = k.appearance, engine = k.imageEngine;
    if (group.isBlank() || name.isBlank()) { warn("请选择 IP 分组并填写角色名称"); return; }
    if ("codex".equals(engine)) {
      String invalid = Protocol.imageSelectionError(k.imageCodex.model);
      if (invalid != null) { warn(invalid); return; }
    }
    String prompt = buildIpCharacterPrompt(group, name, notes);
    d().working = true; refresh();
    Consumer<PrismApp.Job> done = job -> {
      d().working = false;
      if (job == null || job.files.stream().noneMatch(f -> "image".equals(job.artifactKind(f)))) {
        warn("角色生成未取得图片，请查看任务记录"); refresh(); return;
      }
      File image = job.files.stream().filter(f -> "image".equals(job.artifactKind(f))).findFirst().orElseThrow();
      libraryWork(lib -> {
        if (existing == null) lib.add(group, name, notes, image, engine);
        else lib.replaceImage(existing.id(), image, engine);
      }, true);
      refresh();
    };
    if ("codex".equals(engine)) app().submitWorkflowCodexImage("IP 角色生成", prompt,
        k.imageCodex.model, k.imageCodex.effort, k.imageSize, k.imageQuality, k.upscaleEnabled, k.upscaleMode, done);
    else {
      try {
        JSONObject request = new JSONObject().put("capability", "text_to_image").put("profile", k.imageProfile)
            .put("prompt", prompt).put("width", k.imageWidth).put("height", k.imageHeight);
        app().submitWorkflowMedia("IP 角色生成", request, Map.of(), k.upscaleEnabled, k.upscaleMode, done);
      } catch (JSONException e) { d().working = false; warn("图片生成参数有误"); refresh(); }
    }
  }

  // ---- Kids story and script writer ----
  private List<DirectorCharacter> storyCharacters(WorkflowDrafts.Kids k) {
    List<DirectorCharacter> all = new ArrayList<>(k.temporary);
    for (DirectorCharacter ch : d().libraryCharacters) if (indexOf(all, ch.id()) < 0) all.add(ch);
    List<DirectorCharacter> selected = new ArrayList<>();
    for (String id : k.selectedIds) {
      int index = indexOf(all, id);
      if (index >= 0) selected.add(all.get(index));
    }
    return selected;
  }
  private void story(WorkflowDrafts.Kids k) {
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
          if (index >= 0) k.temporary.set(index, new DirectorCharacter(ch.id(), ch.name(), file, null));
          refresh();
        }));
      }
    }
    if (d().libraryEntries.isEmpty() && k.temporary.isEmpty()) a.hint(cast, "可先在角色素材库中创建角色。", MUTED);
    a.hint(cast, "已选择 " + storyCharacters(k).size() + " 位角色", MINT);
    LinearLayout idea = card("STORY / 故事创意与时长");
    prompt(idea, "例：汪汪队和小马宝莉一起去恐龙岛冒险，发现迷路的小三角龙…",
        () -> k.premise, v -> k.premise = v);
    if (!k.shots.isEmpty()) a.hint(idea, "修改创意后，请重新生成扩展剧情以更新已有分镜。", MUTED);
    gap(idea); duration(idea, k.seconds, v -> { if (k.seconds != v) { k.seconds = v; k.shots.clear(); } });
    ui.check(idea, "自动扩展剧情", k.expandStory, v -> { k.expandStory = v; refresh(); });
    if (k.expandStory) {
      LinearLayout text = card("EXPAND / 剧情扩展引擎");
      textEngine(text, k.text);
      btn(text, "生成扩展剧情", () -> expand(k, false));
    }
    if (!k.shots.isEmpty()) {
      LinearLayout preview = card("PREVIEW / 可编辑分镜");
      shotCards(preview, k.shots, storyCharacters(k));
      btn(preview, "＋ 添加镜头", () -> addShot(k.shots));
    }
    LinearLayout output = card("VIDEO / 视频设置与超清");
    video(output, k.video);
    submit("一键生成小朋友故事视频", () -> {
      if (k.expandStory && k.shots.isEmpty()) expand(k, true);
      else submitVideo("小朋友故事视频", storyCharacters(k), storyShots(k), k.video, null);
    });
    btn(a.content, "导入导演模式精调", () -> {
      if (k.expandStory && k.shots.isEmpty()) { warn("请先生成扩展剧情，或关闭自动扩展"); return; }
      List<DirectorShot> shots = storyShots(k);
      if (shots.isEmpty()) { warn("请填写故事创意"); return; }
      toDirector(storyCharacters(k), shots, k.video);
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
      k.shots.clear(); refresh();
    });
    c.addView(row);
  }
  private List<DirectorShot> storyShots(WorkflowDrafts.Kids k) {
    if (!k.shots.isEmpty()) return List.copyOf(k.shots);
    if (k.premise.isBlank()) return List.of();
    List<Integer> plan = planShotFrames(k.seconds, 0);
    List<String> ids = storyCharacters(k).stream().map(DirectorCharacter::id).toList();
    List<DirectorShot> shots = new ArrayList<>();
    for (int i = 0; i < plan.size(); i++) shots.add(new DirectorShot(
        k.premise + "。连续故事的第 " + (i + 1) + " 镜，适合儿童的生动动画画面。", plan.get(i), ids));
    return shots;
  }
  private void expand(WorkflowDrafts.Kids k, boolean chain) {
    if (!canStart() || !validText(k.text)) return;
    if (k.premise.isBlank()) { warn("请先填写故事创意"); return; }
    String premise = k.premise;
    int seconds = k.seconds;
    List<DirectorCharacter> characters = storyCharacters(k);
    generateText("故事扩展", buildKidsExpansionPrompt(premise, characters, seconds, "温暖、明快的儿童动画"), k.text, job -> {
      ParsedScript parsed = parseGeneratedScript(job.result.optString("text", ""), characters, seconds);
      if (parsed.shots().isEmpty()) { warn("未生成有效剧本，请查看原始任务结果"); return; }
      if (!premise.equals(k.premise) || seconds != k.seconds || !characters.equals(storyCharacters(k))) {
        warn("故事草稿已更改；本次扩展结果保留在任务页"); return;
      }
      replace(k.shots, parsed.shots());
      if (chain && k.expandStory) submitVideo("小朋友故事视频", characters, k.shots, k.video, null);
      else warn("扩展剧本已填入，可编辑分镜或导入导演模式");
    });
  }
  private void script() {
    WorkflowDrafts.Script s = d().script;
    LinearLayout mode = card("TYPE / 剧本类型");
    ui.segmented(mode, new String[]{"director","kids"}, new String[]{"通用导演剧本","小朋友扩展剧情"},
        s.target, v -> { s.target = v; refresh(); });
    LinearLayout cast = card("CAST / 出场角色");
    characterCards(cast, s.characters, null, true);
    for (DirectorCharacter ch : s.characters) if (ch.libraryId() == null) {
      gap(cast);
      ui.edit(cast, UiKit.safe(s.descriptions.getOrDefault(ch.id(), "")), UiKit.safe(ch.name()) + " · 外观描述", false,
          v -> s.descriptions.put(ch.id(), v));
    }
    btn(cast, "从素材库选取", () -> pickLibrary(s.characters, false));
    btn(cast, "＋ 临时角色", () -> {
      if (s.characters.size() >= 8) { warn("最多八位角色"); return; }
      input("临时角色名称", "", name -> {
        if (name.isBlank()) { warn("角色名称不能为空"); return; }
        s.characters.add(new DirectorCharacter(UUID.randomUUID().toString(), name.trim(), null, null)); refresh();
      });
    });
    LinearLayout idea = card("IDEA / 创意、风格与节奏");
    prompt(idea, "故事梗概 / 希望发生的情节", () -> s.premise, v -> s.premise = v);
    gap(idea); ui.edit(idea, UiKit.safe(s.style), "风格备注（可选）", true, v -> s.style = v);
    gap(idea); duration(idea, s.seconds, v -> s.seconds = v);
    gap(idea); a.eyebrow(idea, "SHOT COUNT / 镜头数");
    choose(idea, new String[]{"0","2","3","4","5","6"}, new String[]{"自动","2","3","4","5","6"},
        "" + s.shotCount, v -> s.shotCount = Integer.parseInt(v));
    LinearLayout engine = card("ENGINE / 文字生成引擎");
    textEngine(engine, s.text);
    submit("生成详细剧本", () -> generateScript(s));
    if (s.parsed != null) scriptResult(s);
  }
  private void generateScript(WorkflowDrafts.Script s) {
    if (!canStart() || !validText(s.text)) return;
    if (s.premise.isBlank()) { warn("请填写故事创意"); return; }
    List<DirectorCharacter> characters = List.copyOf(s.characters);
    int seconds = s.seconds;
    String premise = s.premise;
    StringBuilder notes = new StringBuilder(s.style);
    for (DirectorCharacter ch : characters) if (s.descriptions.containsKey(ch.id()))
      notes.append("\n").append(ch.name()).append("：").append(s.descriptions.get(ch.id()));
    String prompt = "kids".equals(s.target)
        ? scriptPrompt("扩写适合儿童观看的温暖、生动、友善的动画故事，鼓励合作与友谊。", s.premise, characters, seconds, s.shotCount, notes.toString())
        : buildDirectorScriptPrompt(s.premise, characters, seconds, s.shotCount, notes.toString());
    generateText("剧本生成", prompt, s.text, job -> {
      s.raw = WorkflowProtocol.safe(job.result.optString("text", ""));
      s.parsed = parseGeneratedScript(s.raw, characters, seconds);
      s.generatedCharacters = characters;
      s.generatedPremise = premise; s.generatedSeconds = seconds;
      if (s.parsed.shots().isEmpty()) warn("未生成有效分镜，请查看原始文本");
    });
  }
  private void scriptResult(WorkflowDrafts.Script s) {
    LinearLayout result = card("RESULT / 生成剧本");
    result.addView(a.text(s.parsed.title(), 22, INK, true));
    a.hint(result, (s.parsed.structured() ? "已解析结构化分镜" : "已按文本整理，请核对分镜") + " · "
        + totalFrames(s.parsed.shots()) + " 帧", MINT);
    for (int i = 0; i < s.parsed.shots().size(); i++) {
      DirectorShot shot = s.parsed.shots().get(i);
      gap(result); a.eyebrow(result, "镜头 " + (i + 1) + " · " + shot.frames() + " 帧");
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
        replace(k.shots, s.parsed.shots()); k.premise = s.generatedPremise; k.seconds = s.generatedSeconds;
        k.expandStory = true; k.tab = "story"; switchTo("kids");
      });
    }
  }
  private void toDirector(List<DirectorCharacter> characters, List<DirectorShot> shots, WorkflowDrafts.Video video) {
    WorkflowDrafts.Director dest = d().director;
    replace(dest.characters, characters); replace(dest.shots, shots);
    if (video != null) {
      dest.width = video.width; dest.height = video.height;
      dest.upscaleEnabled = video.upscaleEnabled; dest.upscaleMode = video.upscaleMode;
    }
    switchTo("director");
  }
  private static <T> void replace(List<T> target, List<T> source) {
    List<T> copy = List.copyOf(source); target.clear(); target.addAll(copy);
  }
}
