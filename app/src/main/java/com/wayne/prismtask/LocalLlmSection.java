package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.widget.*;

/** Local language model catalog and independent draft. */
final class LocalLlmSection {
  static final class Draft {
    String model = "", prompt = "", system = "";
    int maxTokens = 1024;
    boolean thinking, showSystem, restoredModel;
  }
  final MainActivity a;
  final UiKit ui;
  LocalLlmSection(MainActivity a) { this.a = a; ui = new UiKit(a); }
  void render() {
    PrismApp app = a.app;
    Draft d = app.llmDraft;
    if (!d.restoredModel || d.model.isBlank()) d.model = MediaProtocol.selectLlmModel(app.llmCatalog, d.model);
    a.title("LOCAL / 本地模型", "在本地模型中思考", "选择已就绪的模型，按最低卡数启动，自动使用可用空闲卡并行推理。");
    LinearLayout models = a.card(a.content);
    a.eyebrow(models, "MODELS / 模型状态");
    if (d.restoredModel && !d.model.isBlank()) a.hint(models, "原模型：" + UiKit.safe(d.model), MUTED);
    if (app.llmCatalog == null) a.hint(models, "暂无模型状态，请配置连接后刷新。", MUTED);
    else for (MediaProtocol.LlmModel m : app.llmCatalog.models()) {
      boolean available = MediaProtocol.available(m);
      LinearLayout row = a.vertical();
      a.pad(row, 12);
      row.addView(a.text(UiKit.safe(m.id()), 16, INK, true));
      if (!m.repo().isBlank()) {
        a.gap(row,4);
        row.addView(a.text(UiKit.safe(m.repo()),11,MUTED,false));
      }
      a.gap(row, 8);
      row.addView(a.text(MediaProtocol.gpuLabel(m), 12, MUTED, true));
      a.gap(row, 4);
      row.addView(a.text(MediaProtocol.llmStatusLabel(m), 12, available ? MINT : CORAL, true));
      if (available) a.touch(row, d.model.equals(m.id()) ? 0xff284b56 : BG, 12, () -> {
        d.model = m.id(); a.renderPreservingScroll();
      });
      row.setSelected(d.model.equals(m.id()));
      models.addView(row);
      a.gap(models, 8);
    }
    ui.button(models, app.refreshingLlm ? "正在刷新…" : "刷新状态", () -> app.refreshLlmModels(true));
    a.gap(a.content, 16);
    if (app.preview) a.hint(a.content,"请退出界面预览后提交真实任务。",CORAL);
    LinearLayout card = a.card(a.content);
    a.eyebrow(card, "OPTIONS / 生成设置");
    ui.choices(card, new String[]{"512", "1024", "2048", "4096", "8192", "16384"}, "" + d.maxTokens,
        v -> { d.maxTokens = Integer.parseInt(v); a.renderPreservingScroll(); });
    ui.check(card, "深度思考", d.thinking, v -> { d.thinking = v; a.renderPreservingScroll(); });
    if (MediaProtocol.showThinkingWarning(d.model, d.thinking)) a.hint(card, MediaProtocol.THINKING_WARNING, AMBER);
    ui.button(card, d.showSystem ? "收起系统提示词" : "系统提示词 +", () -> {
      d.showSystem = !d.showSystem; a.renderPreservingScroll();
    });
    if (d.showSystem) ui.edit(card, d.system, "系统提示词（可选）", true, v -> d.system = v);
    a.gap(card, 12);
    a.eyebrow(card, "PROMPT / 提示词");
    ui.prompt(card, d.prompt, "想和本地模型讨论什么？", v -> d.prompt = v);
    a.gap(a.content, 16);
    ui.submit(a.content, "开始生成", () -> {
      if (app.llmCatalog == null || app.llmCatalog.models().stream().noneMatch(
          m -> m.id().equals(d.model) && m.ready() && m.runnable())) { a.toast("请选择已就绪的模型"); return; }
      if (d.prompt.isBlank()) { a.toast("请输入提示词"); return; }
      a.launchGateway(() -> app.submitLlmJob(d.model, d.prompt, d.maxTokens,
          d.system.isBlank() ? null : d.system, d.thinking));
    }, false);
  }
}
