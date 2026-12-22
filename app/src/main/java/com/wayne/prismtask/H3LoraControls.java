package com.wayne.prismtask;

import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.*;
import static com.wayne.prismtask.Visuals.*;
import static com.wayne.prismtask.MediaProtocol.*;

/** Shared catalog-driven controls for Media Studio, Director and Kids. */
final class H3LoraControls {
  private H3LoraControls() {}

  static void render(MainActivity a, LinearLayout parent, List<LoraSelection> selected, String title, String context) {
    UiKit ui = new UiKit(a);
    List<H3Lora> catalog = a.app.mediaCatalog == null ? List.of() : a.app.mediaCatalog.h3Loras();
    a.gap(parent, 12);
    a.eyebrow(parent, title + " · 最多 6 个");
    LinearLayout status = a.horizontal();
    status.setGravity(Gravity.CENTER_VERTICAL);
    TextView summary = a.text("", 13, MINT, true);
    summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    status.addView(summary, new LinearLayout.LayoutParams(0, -2, 1));
    if (!selected.isEmpty()) status.addView(a.pill("清空", false, () -> {
      selected.clear();
      a.renderPreservingScroll();
    }));
    parent.addView(status);
    TextView warning = a.text("已挂权重偏高（建议单次 ≤4 个、总权重 ≤2.5，避免画面过拟合或畸变）", 12, 0xffffcf80, false);
    warning.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    parent.addView(warning);
    Runnable updateSummary = () -> {
      double total = totalLoraStrength(selected);
      String totalText = Double.isFinite(total) ? String.format(Locale.ROOT, "%.1f", Math.round(total * 10) / 10.0) : "—";
      summary.setText(selected.isEmpty() ? String.format(Locale.ROOT, "已挂 %d / 6", selected.size()) :
          String.format(Locale.ROOT, "已挂 %d / 6 · 总权重 %s", selected.size(), totalText));
      warning.setVisibility(highLoraWeight(selected) ? View.VISIBLE : View.GONE);
    };
    updateSummary.run();
    List<LoraPreset> presets = availableLoraPresets(catalog, context);
    if (!presets.isEmpty()) {
      String[] labels = presets.stream().map(LoraPreset::label).toArray(String[]::new);
      ui.choices(parent, labels, "", choice -> {
        List<H3Lora> live = a.app.mediaCatalog == null ? List.of() : a.app.mediaCatalog.h3Loras();
        for (LoraPreset preset : availableLoraPresets(live, context)) if (preset.label().equals(choice)) {
          selected.clear();
          selected.addAll(preset.selections());
          a.renderPreservingScroll();
          return;
        }
        a.toast("目录已变化，请重新选择预设");
        a.renderPreservingScroll();
      });
    }
    a.hint(parent, catalog.isEmpty() ? "暂无可用 H3 LoRA（将 .safetensors 放入服务端 models/loras/ 后刷新目录）" :
        "将 .safetensors 放入服务端 models/loras/ 后刷新目录", MUTED);
    Map<String,H3Lora> options = new LinkedHashMap<>();
    for (H3Lora item : catalog) options.put(item.name(), item);
    // Retain historical selections even if the current catalog no longer advertises them.
    for (LoraSelection item : selected)
      options.putIfAbsent(item.name(), new H3Lora(item.name(), item.name() + "（目录未列出）", 0.6));
    for (String group : loraGroupOrder(context)) {
      List<H3Lora> items = options.values().stream().filter(item -> group.equals(item.group())).toList();
      if (items.isEmpty()) continue;
      a.gap(parent, 10);
      String groupLabel = items.get(0).groupLabel();
      boolean recommended = group.equals(recommendedLoraGroup(context));
      LinearLayout heading = a.horizontal();
      heading.setGravity(Gravity.CENTER_VERTICAL);
      TextView label = a.text(groupLabel + (!recommended && !"general".equals(group) ? " · Hybrid 可混搭" : ""), 12, INK, true);
      heading.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
      if (recommended) {
        TextView badge = a.text("推荐", 11, MINT, true);
        a.pad(badge, 5);
        badge.setBackground(a.shape(BG, 10, true));
        heading.addView(badge);
      }
      parent.addView(heading);
      for (H3Lora item : items) renderItem(a, ui, parent, selected, item, updateSummary);
    }
    a.gap(parent, 12);
  }

  private static void renderItem(MainActivity a, UiKit ui, LinearLayout parent, List<LoraSelection> selected,
      H3Lora item, Runnable updateSummary) {
    LoraSelection current = selected.stream().filter(s -> s.name().equals(item.name())).findFirst().orElse(null);
    ui.check(parent, UiKit.safe(item.label()), current != null, enabled -> {
      if (enabled && selected.size() >= 6) a.toast("最多挂载 6 个 H3 LoRA");
      else if (enabled) selected.add(new LoraSelection(item.name(), item.defaultStrength()));
      else selected.removeIf(s -> s.name().equals(item.name()));
      a.renderPreservingScroll();
    });
    if (!item.note().isBlank()) a.hint(parent, UiKit.safe(item.note()), MUTED);
    if (current == null) return;
    int index = selected.indexOf(current);
    String value = Double.isFinite(current.strength()) ? Double.toString(current.strength()) : "";
    ui.choices(parent, new String[]{"0.3","0.5","0.6","0.8","1.0"}, value, preset -> {
      selected.set(index, new LoraSelection(item.name(), Double.parseDouble(preset)));
      a.renderPreservingScroll();
    });
    LinearLayout row = a.horizontal();
    LinearLayout entry = a.vertical();
    row.addView(entry, new LinearLayout.LayoutParams(a.dp(136), -2));
    EditText strength = ui.edit(entry, value, "权重 0.0–2.0", false, v -> {
      double number;
      try { number = Double.parseDouble(v); } catch (NumberFormatException ex) { number = Double.NaN; }
      selected.set(index, new LoraSelection(item.name(), number));
      updateSummary.run();
    });
    strength.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
    UiKit.watch(strength, v -> strength.setError(validH3Loras(List.of(selected.get(index))) ? null : "权重须为 0.0–2.0"));
    parent.addView(row);
  }
}
