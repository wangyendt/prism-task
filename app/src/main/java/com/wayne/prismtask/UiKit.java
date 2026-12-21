package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;

/** Shared Prism controls; no backend identifiers are used as task labels. */
final class UiKit {
  final MainActivity a;
  UiKit(MainActivity a) { this.a = a; }

  static AlertDialog showModal(AlertDialog.Builder builder) {
    return showModal(builder.create());
  }

  static AlertDialog showModal(AlertDialog dialog) {
    dialog.setCancelable(true);
    dialog.setCanceledOnTouchOutside(true);
    dialog.show();
    return dialog;
  }

  static String safe(String value) {
    return value == null ? "" : value.replaceAll("(?i)L" + "20", "媒体");
  }
  static String engine(String id) {
    return switch (id) {
      case "media" -> "媒体工坊"; case "llm" -> "本地模型";
      case "workflow", "workflows" -> "工作流"; default -> "CodexTask";
    };
  }
  static String task(String id) {
    return switch (id) {
      case "asr" -> "语音识别 (ASR)"; case "tts" -> "语音合成 (TTS)"; case "audio.clone" -> "语音合成 (TTS · 参考音色)";
      case "text_to_image" -> "文生图"; case "image_to_image" -> "图生图";
      case "multi_image" -> "双图分镜"; case "text_to_video" -> "文生视频";
      case "image_to_video" -> "单图生视频"; case "first_last" -> "首尾帧";
      case "reference_video" -> "多图生视频"; case "extend_video" -> "视频续写";
      case "motion_transfer" -> "动作迁移"; case "video.studio", "studio" -> "视频换脸";
      case "image_upscale" -> "图片超分"; case "video_upscale" -> "视频超分";
      case "depth" -> "深度图"; case "pose" -> "姿态图"; case "segment" -> "物体分割";
      case "extract" -> "视频提取"; case "llm" -> "语言模型";
      default -> "媒体任务";
    };
  }
  static String bytes(long n) {
    if (n < 1024) return n + " B";
    if (n < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KiB", n / 1024d);
    return String.format(Locale.ROOT, "%.1f MiB", n / 1048576d);
  }
  static String time(long ms) {
    return String.format(Locale.ROOT, "%02d:%02d", ms / 60000, ms / 1000 % 60);
  }
  void chips(LinearLayout parent, String[] ids, String[] names, String selected, Consumer<String> choose) {
    HorizontalScrollView sc = new HorizontalScrollView(a);
    sc.setHorizontalScrollBarEnabled(false);
    LinearLayout row = a.horizontal();
    for (int i = 0; i < ids.length; i++) {
      String id = ids[i];
      TextView chip = a.pill(names[i], id.equals(selected), () -> choose.accept(id));
      chip.setSelected(id.equals(selected));
      LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
      if (i > 0) p.leftMargin = a.dp(8);
      row.addView(chip, p);
      if (id.equals(selected)) chip.post(() -> sc.scrollTo(Math.max(0, chip.getRight() - sc.getWidth()), 0));
    }
    sc.addView(row);
    parent.addView(sc, new LinearLayout.LayoutParams(-1, -2));
  }
  void segmented(LinearLayout parent, String[] ids, String[] names, String selected, Consumer<String> choose) {
    LinearLayout row=a.horizontal();
    for(int i=0;i<ids.length;i++){
      String id=ids[i];
      TextView chip=a.pill(names[i],id.equals(selected),()->choose.accept(id));
      chip.setPadding(a.dp(3),a.dp(8),a.dp(3),a.dp(8));
      chip.setSelected(id.equals(selected));
      LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,a.dp(52),1);
      if(i>0)p.leftMargin=a.dp(6);
      row.addView(chip,p);
    }
    parent.addView(row);
  }
  void choices(LinearLayout parent, String[] ids, String selected, Consumer<String> choose) {
    chips(parent, ids, ids, selected, choose);
  }
  CheckBox check(LinearLayout parent, String title, boolean checked, Consumer<Boolean> change) {
    CheckBox c = new CheckBox(a);
    c.setText(title);
    c.setTextColor(INK);
    c.setButtonTintList(ColorStateList.valueOf(MINT));
    c.setMinimumHeight(a.dp(48));
    c.setChecked(checked);
    c.setOnCheckedChangeListener((v, b) -> change.accept(b));
    parent.addView(c);
    return c;
  }
  EditText edit(LinearLayout parent, String value, String hint, boolean multiline, Consumer<String> change) {
    EditText input = a.field(value, hint, false);
    input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | (multiline ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
    if (multiline) {
      input.setSingleLine(false);
      input.setMinLines(3);
      input.setGravity(Gravity.TOP);
    }
    input.setContentDescription(hint);
    watch(input, change);
    parent.addView(input, new LinearLayout.LayoutParams(-1, -2));
    return input;
  }
  EditText prompt(LinearLayout parent, String value, String hint, Consumer<String> change) {
    EditText input = edit(parent, value, hint, true, change);
    a.gap(parent, 8);
    voice(parent, input);
    return input;
  }
  void voice(LinearLayout parent, EditText target) {
    parent.addView(a.button("🎙 语音转文字", null, false, () -> a.voice.open(target)));
  }
  static void watch(EditText input, Consumer<String> change) {
    input.addTextChangedListener(new TextWatcher() {
      public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
      public void onTextChanged(CharSequence s, int start, int before, int count) { change.accept(s.toString()); }
      public void afterTextChanged(Editable e) {}
    });
  }
  void button(LinearLayout parent, String label, Runnable action) {
    parent.addView(a.button(label, null, false, action));
  }
  void submit(LinearLayout parent, String label, Runnable action, boolean busy) {
    View b = a.button(a.app.active != null ? "查看运行中的任务" : a.app.submitting || busy ? "正在准备 / 提交…" : label,
        "arrow", true, () -> {
          if (a.app.active != null) { a.selectedJob = a.app.active; a.page = "result"; a.render(); }
          else action.run();
        });
    b.setEnabled(!a.app.submitting && !busy);
    parent.addView(b, new LinearLayout.LayoutParams(-1, a.dp(56)));
  }
}
