package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.graphics.Bitmap;
import android.widget.*;
import java.io.*;
import java.util.*;
import org.json.*;

/** Task-driven media composer. Each task keeps an independent in-memory draft. */
final class MediaStudioSection {
  static final String[][] GROUPS = {
    {"asr","tts"}, {"text_to_image","image_to_image","multi_image"},
    {"text_to_video","image_to_video","first_last","reference_video","extend_video","motion_transfer","video.studio"},
    {"image_upscale","video_upscale","depth","pose","segment"}
  };
  static final String[] GROUP_NAMES = {"语音","图像","视频","增强与视觉"};
  static final Set<String> GENERATION = Set.of("text_to_image","image_to_image","multi_image",
      "text_to_video","image_to_video","first_last","reference_video","extend_video","motion_transfer");
  static final Set<String> VIDEO_GENERATION = Set.of("text_to_video","image_to_video","first_last",
      "reference_video","extend_video","motion_transfer");
  static final class Draft {
    String profile = "", prompt = "", width = "", height = "", frames = "73", seed = "", voice = "";
    String mode = "swap", algorithm = "v4", variant = "1a", activeFrames = "", upscaleMode = "restore";
    boolean upscale, consent;
    final Map<String, MediaPayload.Slot> slots = new LinkedHashMap<>();
  }
  static final class State {
    String task = "text_to_image";
    final Map<String, Draft> drafts = new HashMap<>();
    Draft draft() { return draft(task); }
    Draft draft(String key) { return drafts.computeIfAbsent(key, k -> new Draft()); }
  }

  final MainActivity a;
  final UiKit ui;
  MediaStudioSection(MainActivity a) { this.a = a; ui = new UiKit(a); }

  static Map<String,String> fallback(String task) {
    String[] ids = switch (task) {
      case "asr" -> new String[]{"paraformer"};
      case "tts" -> new String[]{"voxcpm2"};
      case "text_to_image" -> new String[]{"flux","qwen","portrait"};
      case "image_to_image" -> new String[]{"flux","qwen","zimage"};
      case "multi_image" -> new String[]{"flux"};
      case "text_to_video","image_to_video","first_last","extend_video" -> new String[]{"h3"};
      case "reference_video" -> new String[]{"h3","depth"};
      case "motion_transfer" -> new String[]{"wan","tara"};
      case "image_upscale","video_upscale" -> new String[]{"restore","alternate","fast"};
      case "depth","pose","segment" -> new String[]{"default"};
      default -> new String[]{"default"};
    };
    Map<String,String> out = new LinkedHashMap<>();
    for (String id : ids) out.put(id, profileName(task, id));
    return out;
  }
  static String profileName(String task, String id) {
    String key = id.toLowerCase(Locale.ROOT);
    if (key.equals("restore") || key.contains("seedvr")) return "SeedVR2";
    if (key.equals("alternate") || key.contains("esrgan")) return "RealESRGAN";
    if (key.equals("fast") || key.contains("span")) return "2× SPAN";
    if (key.contains("flux")) return "FLUX.3" + (task.equals("image_to_image") ? " 编辑" : "");
    if (key.contains("qwen")) return task.equals("image_to_image") ? "Qwen 编辑" : "Qwen 2.1";
    if (key.contains("zimage") || key.contains("z-image") || key.contains("realistic") || key.equals("portrait"))
      return task.equals("image_to_image") ? "Z-Image 重绘" : "写实定妆";
    if (key.contains("wan")) return task.equals("motion_transfer") ? "Wan Animate 2" : "Wan";
    if (key.contains("h3") || key.equals("tara")) return task.equals("motion_transfer") ? "H3 TARA" : "H3";
    if (key.equals("depth")) return "H3 + Depth";
    if (key.equals("voxcpm2")) return "VoxCPM2";
    if (key.equals("default")) return switch(task) {
      case "depth" -> "Depth Anything V2"; case "pose" -> "RT-DETR + SDPose";
      case "segment" -> "SAM 3.1"; default -> "服务默认";
    };
    if (key.contains("paraformer")) return "Paraformer";
    if (key.contains("cosyvoice")) return "CosyVoice";
    return UiKit.safe(id);
  }
  Map<String,String> profiles(String task) {
    MediaProtocol.MediaCatalog c = a.app.mediaCatalog;
    if (c == null || !c.routes().containsKey(task) || c.routes().get(task).isEmpty()) return fallback(task);
    Map<String,String> result = new LinkedHashMap<>();
    c.routes().get(task).forEach((profile, route) -> {
      JSONObject metadata = c.tasks().get(route);
      if (metadata == null || metadata.optBoolean("enabled", true))
        result.put(profile, profileName(task, profile));
    });
    return result;
  }
  static List<String> required(String task, Draft d) {
    return switch (task) {
      case "asr" -> List.of("audio");
      case "image_to_image","image_to_video","image_upscale","depth","pose","segment" -> List.of("image");
      case "first_last" -> List.of("first","last");
      case "multi_image" -> List.of("actor","partner");
      case "reference_video" -> d.profile.equals("depth") ? List.of("actor","partner","scene","depth") : List.of("ref0");
      case "extend_video","video_upscale" -> List.of("video");
      case "motion_transfer" -> List.of("actor","video");
      case "video.studio" -> d.mode.equals("upscale") ? List.of("video") :
          d.mode.equals("wan_refine") ? List.of("video","ref0","actor") : List.of("video","ref0");
      default -> List.of();
    };
  }
  static List<String> allowed(String task, Draft d) {
    List<String> slots = new ArrayList<>(required(task,d));
    if (task.equals("reference_video") && !d.profile.equals("depth")) for (int i=1;i<6;i++) slots.add("ref"+i);
    if (task.equals("video.studio") && !d.mode.equals("upscale")) {
      for (int i=1;i<5;i++) slots.add("ref"+i);
      if (d.mode.equals("refine")) slots.add("audio_source");
    }
    return slots;
  }
  static String slotMime(String slot) {
    return slot.equals("audio") ? "audio/*" :
        slot.equals("video") || slot.equals("audio_source") ? "video/*" : "image/*";
  }
  static String slotLabel(String slot) {
    if (slot.startsWith("ref")) return "参考图 " + (Integer.parseInt(slot.substring(3))+1);
    return switch (slot) {
      case "audio" -> "音频"; case "video" -> "源视频"; case "first" -> "首帧";
      case "last" -> "尾帧"; case "actor" -> "人物 / 全身参考图"; case "partner" -> "第二张人物参考图";
      case "scene" -> "场景参考图"; case "depth" -> "深度参考图"; case "audio_source" -> "音轨源视频（可选）";
      default -> "输入图片";
    };
  }
  void render() {
    State state = a.app.mediaDraft;
    String task = state.task;
    Draft d = state.draft();
    a.title("MEDIA / 媒体工坊", "让创意流动", "语音、影像、视频与视觉增强，按任务选择模型。");
    LinearLayout selector = a.card(a.content);
    for (int i=0;i<GROUPS.length;i++) {
      a.eyebrow(selector, GROUP_NAMES[i]);
      String[] ids = GROUPS[i];
      ui.chips(selector, ids, Arrays.stream(ids).map(UiKit::task).toArray(String[]::new), task, id -> {
        state.task = id; a.renderPreservingScroll();
      });
      if (i<GROUPS.length-1) a.gap(selector, 14);
    }
    a.gap(a.content,16);
    LinearLayout form = a.card(a.content);
    a.eyebrow(form, UiKit.task(task));
    boolean studio = task.equals("video.studio");
    if (studio) studioOptions(form,d);
    else {
      Map<String,String> profiles = profiles(task);
      if (!profiles.containsKey(d.profile)) d.profile = profiles.keySet().stream().findFirst().orElse("");
      if (profiles.isEmpty()) a.hint(form,"此任务暂无可用模型",CORAL);
      else ui.chips(form, profiles.keySet().toArray(new String[0]), profiles.values().toArray(new String[0]),
          d.profile, v -> { d.profile=v; a.renderPreservingScroll(); });
    }
    a.gap(form,12);
    List<String> slots = allowed(task,d);
    for (String slot : slots) {
      // Optional references appear progressively, preserving ordered contiguous keys.
      if (slot.startsWith("ref") && !required(task,d).contains(slot) &&
          !d.slots.containsKey(slot) && !d.slots.containsKey("ref"+(Integer.parseInt(slot.substring(3))-1))) continue;
      input(form,task,d,slot);
    }
    if (GENERATION.contains(task) || task.equals("tts") || task.equals("segment") || studio && d.mode.equals("wan_refine")) {
      a.eyebrow(form,"PROMPT / 提示词");
      ui.prompt(form,d.prompt, task.equals("tts") ? "输入要朗读的文字" : "描述你想创作的内容",v -> d.prompt=v);
      a.gap(form,12);
    }
    if (GENERATION.contains(task)) {
      if (hasDimensions(task,d.profile)) dimensions(form,d);
      else a.hint(form,"此模型输出尺寸随参考图自动确定。",MUTED);
      if (VIDEO_GENERATION.contains(task)) frames(form,d,false);
      ui.edit(form,d.seed,"随机种子（可选）",false,v -> d.seed=v).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
      a.gap(form,12);
      a.eyebrow(form,"超清增强");
      ui.check(form,"生成后自动超清",d.upscale,v -> d.upscale=v);
      ui.chips(form,new String[]{"restore","alternate","fast"},new String[]{"SeedVR2（推荐）","RealESRGAN","2× SPAN"},
          d.upscaleMode,v -> { d.upscaleMode=v; a.renderPreservingScroll(); });
      a.gap(form,8);
      a.hint(form,"短片（≤73 帧）使用所选模型；长视频自动切换为 2× SPAN 流式增强，保留音轨。",MUTED);
    }
    if (task.equals("tts")) {
      ui.edit(form,d.voice,"音色 / 语气描述（可选）",true,v -> d.voice=v);
      ui.edit(form,d.seed,"随机种子（可选）",false,v -> d.seed=v).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
      a.hint(form,"朗读文本最多 500 字。",MUTED);
    }
    if (studio && d.mode.equals("wan_refine")) {
      frames(form,d,true);
      ui.edit(form,d.activeFrames,"有效动作帧数（可选）",false,v -> d.activeFrames=v)
          .setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    }
    a.gap(a.content,16);
    if (a.app.preview) a.hint(a.content,"请退出界面预览后提交真实任务。",CORAL);
    ui.submit(a.content,"提交媒体任务",() -> submit(task,d),a.mediaPreparing || a.inputsUi.busy);
  }
  static boolean hasDimensions(String task,String profile) {
    return GENERATION.contains(task) && !(task.equals("image_to_image") && (profile.equals("qwen") || profile.equals("zimage")));
  }
  void studioOptions(LinearLayout form,Draft d) {
    ui.chips(form,new String[]{"swap","refine","wan_refine","upscale"},
        new String[]{"原片换脸","精修","重绘+精修","纯 2× 超分"},d.mode,
        v -> { d.mode=v; d.consent=false; a.renderPreservingScroll(); });
    a.gap(form,8);
    if (!d.mode.equals("upscale")) {
      ui.chips(form,new String[]{"v4","fast"},new String[]{"V4 高精（默认）","Fast 快速"},d.algorithm,
          v -> { d.algorithm=v; a.renderPreservingScroll(); });
      a.gap(form,8);
      ui.chips(form,new String[]{"1a","1b","1c"},new String[]{"HyperSwap 1A","1B","1C"},d.variant,
          v -> { d.variant=v; a.renderPreservingScroll(); });
      ui.check(form,"2× SPAN 超清",d.upscale,v -> d.upscale=v);
    }
    ui.check(form,"我确认已获得所有人物及素材的使用授权",d.consent,v -> d.consent=v);
    if (!a.app.hasToken("studio")) a.hint(form,"请在连接页配置高级视频工坊密钥。",CORAL);
  }
  void dimensions(LinearLayout form,Draft d) {
    if (d.width.isEmpty()) { d.width = VIDEO_GENERATION.contains(a.app.mediaDraft.task) ? "832" : "1024";
      d.height = VIDEO_GENERATION.contains(a.app.mediaDraft.task) ? "480" : "1024"; }
    a.eyebrow(form,"尺寸 / 32 的倍数 · ≤125 万像素");
    String[] ids = {"768×896","832×1408","1024×1024","832×480","512×320","512×896"};
    ui.choices(form,ids,d.width+"×"+d.height,v -> {
      String[] wh=v.split("×"); d.width=wh[0]; d.height=wh[1]; a.renderPreservingScroll();
    });
    LinearLayout row=a.horizontal();
    LinearLayout w=a.vertical(), h=a.vertical();
    row.addView(w,new LinearLayout.LayoutParams(0,-2,1));
    row.addView(h,new LinearLayout.LayoutParams(0,-2,1));
    ui.edit(w,d.width,"宽度",false,v -> d.width=v).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    ui.edit(h,d.height,"高度",false,v -> d.height=v).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    form.addView(row);
    a.gap(form,12);
  }
  void frames(LinearLayout form,Draft d,boolean replacement) {
    boolean wan = replacement || d.profile.toLowerCase(Locale.ROOT).contains("wan");
    a.eyebrow(form,wan ? "帧数 / 4n+1" : "帧数 / 5+17n");
    ui.choices(form,wan ? replacement ? new String[]{"41","73","81"} : new String[]{"41","73","81","177"} :
        new String[]{"39","56","73","90","124","175","243"},d.frames,
        v -> { d.frames=v; a.renderPreservingScroll(); });
    ui.edit(form,d.frames,"自定义帧数",false,v -> d.frames=v).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    a.gap(form,12);
  }
  void input(LinearLayout parent,String task,Draft d,String slot) {
    String mime = slotMime(slot);
    a.eyebrow(parent,slotLabel(slot));
    MediaPayload.Slot value=d.slots.get(slot);
    if (value!=null) {
      if (mime.startsWith("image")) parent.addView(a.imageView(value.file(),600),new LinearLayout.LayoutParams(-1,a.dp(140)));
      else if (mime.startsWith("video")) {
        ImageView thumbnail=new ImageView(a);
        thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
        parent.addView(thumbnail,new LinearLayout.LayoutParams(-1,a.dp(136)));
        TextView meta=a.text("读取视频信息…",12,MUTED,false); parent.addView(meta);
        a.app.io.execute(() -> {
          try {
            MediaProcessor.VideoMeta m=MediaProcessor.probeVideo(a,value.file());
            Bitmap bitmap=MediaProcessor.videoThumbnail(value.file(),480);
            a.runOnUiThread(() -> { thumbnail.setImageBitmap(bitmap); meta.setText(VideoTrimDialog.description(m)); });
          } catch(Exception e) { a.runOnUiThread(() -> meta.setText("无法读取视频信息")); }
        });
        ui.button(parent,"裁剪 / 压缩视频",() -> VideoTrimDialog.open(a, value.file(),task.equals("video.studio"),
            f -> { d.slots.put(slot,new MediaPayload.Slot(f,"video/mp4")); a.renderPreservingScroll(); }));
      } else a.players.audio(parent,value.file());
      a.hint(parent,UiKit.bytes(value.file().length()),MUTED);
      ui.button(parent,"移除素材",() -> {
        if (slot.startsWith("ref")) {
          int n=Integer.parseInt(slot.substring(3));
          for (int i=n;i<6;i++) {
            MediaPayload.Slot next=d.slots.remove("ref"+(i+1));
            if(next==null) d.slots.remove("ref"+i); else d.slots.put("ref"+i,next);
          }
        } else d.slots.remove(slot);
        d.consent=false;
        a.renderPreservingScroll();
      });
    }
    ui.button(parent,value==null ? "选择 / 导入素材" : "替换素材",() -> a.inputsUi.sources(task,slot));
    a.gap(parent,12);
  }
  void submit(String task,Draft d) {
    boolean studio=task.equals("video.studio");
    if (a.app.preview) { a.toast("请退出界面预览后提交真实任务"); return; }
    if (studio && (!d.consent || !a.app.hasToken("studio"))) { a.toast("请确认素材授权并配置高级视频工坊密钥"); return; }
    if (!studio && !a.app.hasToken("media")) { a.toast("请先配置媒体工坊密钥"); return; }
    if (!studio && d.profile.isBlank()) { a.toast("请选择模型"); return; }
    if (task.equals("tts") && d.prompt.length()>500) { a.toast("朗读文本最多 500 字"); return; }
    for (String slot:required(task,d)) if(!d.slots.containsKey(slot)) { a.toast("请添加"+slotLabel(slot)); return; }
    if ((GENERATION.contains(task) || task.equals("tts") || task.equals("segment") || studio && d.mode.equals("wan_refine")) && d.prompt.isBlank()) {
      a.toast("请输入提示词"); return;
    }
    JSONObject job=new JSONObject();
    try {
      if (studio) {
        job.put("task","video.studio").put("mode",d.mode).put("algorithm",d.algorithm).put("variant",d.variant)
           .put("consent",true).put("upscale",d.upscale || d.mode.equals("upscale"));
      } else job.put("capability",task).put("profile",d.profile);
      if (GENERATION.contains(task) || task.equals("tts") || task.equals("segment") || studio && d.mode.equals("wan_refine")) job.put("prompt",d.prompt);
      if (hasDimensions(task,d.profile)) {
        int w=Integer.parseInt(d.width),h=Integer.parseInt(d.height);
        if(!MediaProtocol.validDimensions(w,h)) throw new IllegalArgumentException();
        job.put("width",w).put("height",h);
      }
      if ((GENERATION.contains(task) || task.equals("tts")) && !d.seed.isBlank()) job.put("seed",Long.parseLong(d.seed));
      if (VIDEO_GENERATION.contains(task) || studio && d.mode.equals("wan_refine")) {
        int f=Integer.parseInt(d.frames);
        boolean wan=studio || d.profile.toLowerCase(Locale.ROOT).contains("wan");
        if(!(wan ? MediaProtocol.validWanFrames(f,studio) : MediaProtocol.validH3Frames(f))) throw new IllegalArgumentException();
        job.put("frames",f);
        if(studio && !d.activeFrames.isBlank()) {
          int n=Integer.parseInt(d.activeFrames); if(n<1 || n>f) throw new IllegalArgumentException();
          job.put("active_frames",n);
        }
      }
      if(task.equals("tts") && !d.voice.isBlank()) job.put("voice",d.voice);
    } catch(Exception e) { a.toast("请检查尺寸、帧数和随机种子"); return; }
    Map<String,MediaPayload.Slot> snapshot=new LinkedHashMap<>();
    for(String slot:allowed(task,d)) if(d.slots.containsKey(slot)) snapshot.put(slot,d.slots.get(slot));
    boolean upscale=GENERATION.contains(task)&&d.upscale;
    String upscaleMode=d.upscaleMode;
    String endpoint=a.app.mediaBase;
    a.mediaPreparing=true; a.renderPreservingScroll();
    a.app.io.execute(() -> {
      Map<String,MediaPayload.Slot> prepared=new LinkedHashMap<>();
      List<File> temp=new ArrayList<>();
      try {
        int imageCount=(int)snapshot.values().stream().filter(x->x.mime().startsWith("image/")).count();
        int videoCount=(int)snapshot.values().stream().filter(x->x.mime().startsWith("video/")).count();
        for(var entry:snapshot.entrySet()) {
          MediaPayload.Slot value=entry.getValue();
          if(value.mime().startsWith("image/")) {
            File dst=File.createTempFile("prepared-",".jpg",a.getCacheDir()); temp.add(dst);
            MediaProcessor.prepareImageForMedia(a,value.file(),studio?MediaProcessor.STUDIO_PIXELS:MediaProcessor.MEDIA_PIXELS,
                MediaProcessor.MEDIA_EDGE,dst);
            prepared.put(entry.getKey(),new MediaPayload.Slot(dst,"image/jpeg"));
          } else if(value.mime().startsWith("video/")) {
            MediaProcessor.VideoMeta meta=MediaProcessor.probeVideo(a,value.file());
            if(studio && meta.durationMs()>20000) throw new IOException("请先裁剪视频至 20 秒以内");
            File dst=File.createTempFile("prepared-",".mp4",a.getCacheDir()); temp.add(dst);
            long budget=Math.max(8, (40L-Math.min(24,imageCount*4))/Math.max(1,videoCount))*1048576;
            MediaProcessor.prepareVideo(a,value.file(),0,0,studio?2_073_600:1_250_000,studio?600:250,budget,dst);
            prepared.put(entry.getKey(),new MediaPayload.Slot(dst,"video/mp4"));
          } else prepared.put(entry.getKey(),value);
        }
        long total=prepared.values().stream().mapToLong(x->x.file().length()).sum();
        if(total>46L*1048576) throw new IOException("素材合计过大，请缩短视频或减少图片");
        a.runOnUiThread(() -> {
          a.mediaPreparing=false;
          if(a.isDestroyed() || !endpoint.equals(a.app.mediaBase) || a.app.active!=null || a.app.submitting) {
            temp.forEach(File::delete);
            a.toast("连接或任务状态已变化，请重新提交");
            a.renderPreservingScroll();
            return;
          }
          PrismApp.Listener cleanup = new PrismApp.Listener() {
            @Override public void changed(String event) {
              if ("job".equals(event) && !a.app.submitting) {
                a.app.listeners.remove(this);
                a.app.io.execute(() -> temp.forEach(File::delete));
              }
            }
          };
          a.app.listeners.add(cleanup);
          a.launchGateway(() -> {
            if(studio) a.app.submitStudioJob(job,prepared); else a.app.submitMediaJob(job,prepared,upscale,upscaleMode);
          });
          if (!a.app.submitting) {
            a.app.listeners.remove(cleanup);
            a.app.io.execute(() -> temp.forEach(File::delete));
          }
          if(studio) d.consent=false;
          a.renderPreservingScroll();
        });
      } catch(Exception e) {
        temp.forEach(File::delete);
        a.runOnUiThread(() -> { a.mediaPreparing=false; a.toast("素材处理失败，请缩短视频或减少素材后重试"); a.renderPreservingScroll(); });
      }
    });
  }
}
