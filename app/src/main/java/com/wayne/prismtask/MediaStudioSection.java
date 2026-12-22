package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.graphics.Bitmap;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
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
  private static final List<String> DIMENSION_SOURCE_PRIORITY = List.of("image","first","ref0","video",
      "actor","last","partner","scene","ref1","ref2","ref3","ref4","ref5");
  static final class Draft {
    boolean restoredModel;
    String profile = "", prompt = "", width = "", height = "", frames = "73", seed = "", voice = "";
    String mode = "swap", algorithm = "v4", variant = "1a", activeFrames = "", upscaleMode = "restore";
    boolean upscale, consent, cloneVoice;
    String promptText="", voiceId="", audioName="新音色";
    final List<MediaProtocol.LoraSelection> loras = new ArrayList<>();
    final Map<String, MediaPayload.Slot> slots = new LinkedHashMap<>();
    final Map<String, PrismApp.InlineExtraction> extracts = new HashMap<>();
    PrismApp.InlineExtraction extraction(String slot) {
      return extracts.computeIfAbsent(slot, key -> new PrismApp.InlineExtraction());
    }
  }
  static final class State {
    String task = "text_to_image";
    final Map<String, Draft> drafts = new HashMap<>();
    Draft draft() { return draft(task); }
    Draft draft(String key) { return drafts.computeIfAbsent(key, k -> new Draft()); }
  }

  final MainActivity a;
  final UiKit ui;
  private long dimensionFitRequest;
  MediaStudioSection(MainActivity a) { this.a = a; ui = new UiKit(a); }

  static Map<String,String> fallback(String task) {
    String[] ids = switch (task) {
      case "asr" -> new String[]{"paraformer"};
      case "tts" -> new String[]{"voxcpm2"};
      case "text_to_image" -> new String[]{"flux","qwen","portrait"};
      case "image_to_image" -> new String[]{"flux","qwen","zimage"};
      case "multi_image" -> new String[]{"flux"};
      case "text_to_video","image_to_video","first_last","extend_video" -> new String[]{"h3","h3_eros"};
      case "reference_video" -> new String[]{"h3","h3_eros","depth"};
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
    if (key.contains("eros")) return "H3 Eros Max";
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
      case "tts" -> d.cloneVoice ? List.of("audio") : List.of();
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
  static List<String> referenceSlots(String task, Draft d) {
    return allowed(task,d).stream().filter(slot -> slot.startsWith("ref")).toList();
  }
  static List<String> emptyReferenceSlots(String task, Draft d) {
    return referenceSlots(task,d).stream().filter(slot -> !d.slots.containsKey(slot)).toList();
  }
  static List<String> imageDestinationSlots(String task, Draft d, String clicked) {
    List<String> allowed = allowed(task,d);
    List<String> result = new ArrayList<>();
    if (!allowed.contains(clicked) || !slotMime(clicked).startsWith("image")) return result;
    result.add(clicked);
    for (String candidate : allowed) {
      if (!candidate.equals(clicked) && slotMime(candidate).startsWith("image") && !d.slots.containsKey(candidate))
        result.add(candidate);
    }
    return result;
  }
  static void removeReference(String task, Draft d, String slot) {
    List<String> keys=referenceSlots(task,d);
    if (!keys.contains(slot)) return;
    d.slots.remove(slot);
    writeReferences(d,keys,keys.stream().map(d.slots::get).filter(Objects::nonNull).toList());
  }
  private static void writeReferences(Draft d,List<String> keys,List<MediaPayload.Slot> values) {
    for (int i=0;i<keys.size();i++) {
      if (i<values.size()) d.slots.put(keys.get(i),values.get(i));
      else d.slots.remove(keys.get(i));
    }
    d.consent=false;
  }
  static int appendReferences(String task,Draft d,List<MediaPayload.Slot> added) {
    List<String> keys=referenceSlots(task,d);
    List<MediaPayload.Slot> values=new ArrayList<>(keys.stream().map(d.slots::get).filter(Objects::nonNull).toList());
    int count=Math.min(keys.size()-values.size(),added.size());
    if (count>0) {
      values.addAll(added.subList(0,count));
      writeReferences(d,keys,values);
    }
    return count;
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
        if (!state.task.equals(id)) dimensionFitRequest++;
        state.task = id; a.renderPreservingScroll();
      });
      if (i<GROUPS.length-1) a.gap(selector, 14);
    }
    a.gap(a.content,16);
    LinearLayout form = a.card(a.content);
    a.eyebrow(form, UiKit.task(task));
    boolean studio = task.equals("video.studio");
    if (task.equals("tts")) ui.chips(form,new String[]{"default","clone"},new String[]{"默认音色","参考音色克隆"},
        d.cloneVoice?"clone":"default",v->{d.cloneVoice=v.equals("clone");d.consent=false;a.renderPreservingScroll();});
    if (task.equals("tts") && d.cloneVoice) {
      a.hint(form,"VoxCPM2 Clone",MUTED);voiceLibrary(form,d);
    } else if (studio) studioOptions(form,d);
    else {
      Map<String,String> profiles = profiles(task);
      if (!profiles.containsKey(d.profile) && (!d.restoredModel || d.profile.isBlank())) d.profile = profiles.keySet().stream().findFirst().orElse("");
      if (!profiles.containsKey(d.profile) && !d.profile.isBlank()) a.hint(form, "原模型：" + UiKit.safe(d.profile), CORAL);
      if (profiles.isEmpty()) a.hint(form,"此任务暂无可用模型",CORAL);
      else ui.chips(form, profiles.keySet().toArray(new String[0]), profiles.values().toArray(new String[0]),
          d.profile, v -> { if (!d.profile.equals(v)) dimensionFitRequest++; d.profile=v; a.renderPreservingScroll(); });
    }
    a.gap(form,12);
    List<String> slots=allowed(task,d), refs=referenceSlots(task,d);
    List<String> named=slots.stream().filter(slot -> !refs.contains(slot) && slotMime(slot).startsWith("image")).toList();
    for (String slot : slots) {
      if (refs.contains(slot)) {
        if (slot.equals(refs.get(0))) referenceSection(form,task,d,refs);
      } else if (named.size()>1 && named.contains(slot)) {
        if (slot.equals(named.get(0))) pairedImages(form,task,d,named);
      } else { if(task.equals("tts")) a.eyebrow(form,"本次参考音频 / 临时参考音频"); input(form,task,d,slot); }
    }
    if (GENERATION.contains(task) || task.equals("tts") || task.equals("segment") || studio && d.mode.equals("wan_refine")) {
      a.eyebrow(form,"PROMPT / 提示词");
      ui.prompt(form,d.prompt, task.equals("tts") ? "输入要朗读的文字" : "描述你想创作的内容",v -> d.prompt=v);
      a.gap(form,12);
    }
    if (MediaProtocol.supportsH3Loras(task,d.profile))
      H3LoraControls.render(a, form, d.loras, "H3 LoRA", MediaProtocol.loraTaskContext(task, d.profile));
    if (GENERATION.contains(task)) {
      if (hasDimensions(task,d.profile)) dimensions(form,task,d);
      else a.hint(form,"此模型输出尺寸随参考图自动确定。",MUTED);
      if (VIDEO_GENERATION.contains(task)) frames(form,d,false);
      ui.edit(form,d.seed,"随机种子（可选）",false,v -> d.seed=v).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
      a.gap(form,12);
      a.eyebrow(form,"超清增强");
      ui.check(form,"生成后自动超清",d.upscale,v -> d.upscale=v);
      ui.chips(form,new String[]{"restore","alternate","fast"},new String[]{"SeedVR2（推荐）","RealESRGAN","2× SPAN"},
          d.upscaleMode,v -> { d.upscaleMode=v; a.renderPreservingScroll(); });
      a.gap(form,8);
      if (VIDEO_GENERATION.contains(task)) a.hint(form,"全长度视频均按所选模型多卡并行超清，自动调用空闲 GPU 并保留原音轨。",MUTED);
    }
    if (task.equals("video_upscale")) a.hint(form,"全长度视频均按所选模型多卡并行超清，自动调用空闲 GPU 并保留原音轨。",MUTED);
    if (task.equals("tts")) {
      if (d.cloneVoice) {
        if (d.slots.get("audio")!=null && d.voiceId.isBlank())
          ui.button(form,"存入音色素材库",()->editVoice(d,null,d.slots.get("audio"),d.audioName));
        ui.edit(form,d.promptText,"参考音频原文（可选，填了克隆更稳）",true,v -> d.promptText=v);
        ui.check(form,"我确认已获得该参考音色的使用授权",d.consent,v -> d.consent=v);
        if (!a.app.hasToken("studio")) a.hint(form,"请在连接设置配置高级视频工坊密钥。",CORAL);
      } else ui.edit(form,d.voice,"音色 / 语气描述（可选）",true,v -> d.voice=v);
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
  private void selectVoice(Draft d, VoiceLibrary.Voice voice) {
    if (d.voiceId.equals(voice.id())) {
      d.slots.remove("audio");d.voiceId="";d.promptText="";
    } else {
      File file=a.app.voiceLibrary.audio(voice);
      if (!file.isFile()) { a.toast("参考音频已不存在"); return; }
      d.slots.put("audio",new MediaPayload.Slot(file,voice.mime()));
      d.voiceId=voice.id();d.audioName=voice.name();d.promptText=voice.transcript();
    }
    d.consent=false;a.renderPreservingScroll();
  }
  private void voiceLibrary(LinearLayout form,Draft d) {
    a.eyebrow(form,"音色素材库");
    VoiceLibrary lib=a.app.voiceLibrary;
    if (lib==null) { a.hint(form,a.app.voiceLibraryLoading?"正在加载音色…":"无法读取音色素材库",CORAL);return; }
    actions(form,action("批量导入","批量导入参考音频",false,()->a.inputsUi.pickVoices()),
        action("录制新音色","录制新音色",false,()->a.inputsUi.record(file->editVoice(d,null,new MediaPayload.Slot(file,"audio/wav"),"新音色"))));
    for (VoiceLibrary.Voice v:lib.list()) {
      LinearLayout card=mediaCard();
      boolean selected=d.voiceId.equals(v.id());
      card.addView(a.text(v.name()+(selected?" · 已选择":""),15,selected?MINT:INK,true));
      a.hint(card,UiKit.bytes(v.size())+" · "+v.mime(),MUTED);
      if (!v.transcript().isBlank()) a.hint(card,v.transcript().substring(0,Math.min(120,v.transcript().length())),MUTED);
      File file=lib.audio(v);
      if (file.isFile()) a.players.compactAudio(card,file);
      actions(card,action(selected?"取消选择":"选择","选择参考音色 "+v.name(),false,()->selectVoice(d,v)),
          action("编辑 / 改名","编辑音色 "+v.name(),false,()->editVoice(d,v,null,v.name())),
          action("删除","删除音色 "+v.name(),true,()->UiKit.showModal(new android.app.AlertDialog.Builder(a)
              .setTitle("删除音色？").setMessage(v.name()).setNegativeButton("取消",null).setPositiveButton("删除",(dialog,w)->{
                a.app.io.execute(()->{
                  try { lib.delete(v.id());a.runOnUiThread(()->{
                    if(d.voiceId.equals(v.id())){d.slots.remove("audio");d.voiceId="";d.promptText="";d.consent=false;}
                    a.renderPreservingScroll();
                  }); } catch(Exception e) { a.runOnUiThread(()->a.toast("删除失败")); }
                });
              }))));
      form.addView(card);a.gap(form,8);
    }
  }
  private void editVoice(Draft d,VoiceLibrary.Voice old,MediaPayload.Slot audio,String defaultName) {
    VoiceLibrary lib=a.app.voiceLibrary;
    if(lib==null){a.toast("音色素材库不可用");return;}
    LinearLayout content=a.vertical();a.pad(content,20);
    a.eyebrow(content,"说话人名称");
    EditText name=ui.edit(content,defaultName,"说话人名称",false,v->{});
    a.eyebrow(content,"参考音频原文（可选）");
    EditText transcript=ui.edit(content,old==null?(audio==d.slots.get("audio")?d.promptText:""):old.transcript(),"参考音频原文（可选）",true,v->{});
    transcript.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(1000)});
    android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(a).setTitle(old==null?"存入音色素材库":"编辑音色")
        .setView(content).setNegativeButton("取消",null).setPositiveButton("保存",null).create();
    dialog.setOnShowListener(v->dialog.getButton(-1).setOnClickListener(b->{
      String n=name.getText().toString().trim(),t=transcript.getText().toString();
      if(n.isEmpty()){name.setError("请输入音色名称");return;}
      b.setEnabled(false);
      a.app.io.execute(()->{
        try {
          VoiceLibrary.Voice saved=old==null?lib.add(n,t,audio.mime(),audio.file()):lib.edit(old.id(),n,t);
          a.runOnUiThread(()->{
            if(old==null||d.voiceId.equals(saved.id())){
              d.slots.put("audio",new MediaPayload.Slot(lib.audio(saved),saved.mime()));
              d.voiceId=saved.id();d.audioName=saved.name();d.promptText=saved.transcript();d.consent=false;
            }
            dialog.dismiss();a.renderPreservingScroll();
          });
        } catch(Exception e){a.runOnUiThread(()->{b.setEnabled(true);a.toast("保存音色失败，请检查音频格式和大小");});}
      });
    }));
    UiKit.showModal(dialog);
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
  static List<String> dimensionSourceSlots(String task,Draft d) {
    if (!hasDimensions(task,d.profile)) return List.of();
    List<String> allowed = allowed(task,d);
    return DIMENSION_SOURCE_PRIORITY.stream().filter(allowed::contains).toList();
  }
  static String dimensionSourceSlot(String task,Draft d) {
    return dimensionSourceSlots(task,d).stream().filter(slot -> d.slots.get(slot)!=null).findFirst().orElse(null);
  }
  private boolean dimensionFitCurrent(long request,String task,Draft d,String profile,String slot,MediaPayload.Slot asset) {
    State state = a.app.mediaDraft;
    return request==dimensionFitRequest && !a.isDestroyed() && !a.isFinishing() && a.page.equals("studio")
        && a.app.engine.equals("media") && state.task.equals(task) && state.drafts.get(task)==d
        && d.profile.equals(profile) && slot.equals(dimensionSourceSlot(task,d)) && d.slots.get(slot)==asset;
  }
  private void matchSourceDimensions(String task,Draft d) {
    long request = ++dimensionFitRequest;
    String slot = dimensionSourceSlot(task,d);
    if (slot==null) {
      a.toast(dimensionSourceSlots(task,d).contains("video") ? "请先添加参考图片或视频" : "请先添加输入图片");
      return;
    }
    MediaPayload.Slot asset = d.slots.get(slot);
    String profile = d.profile;
    a.app.io.execute(() -> {
      try {
        int[] src;
        if (slotMime(slot).startsWith("video")) {
          MediaProcessor.VideoMeta meta = MediaProcessor.probeVideo(a,asset.file());
          // Metadata reports encoded bounds; match the displayed orientation.
          src = meta.rotation()==90 || meta.rotation()==270 ? new int[]{meta.height(),meta.width()}
              : new int[]{meta.width(),meta.height()};
        } else src = ImageDecoder.probeDimensions(asset.file());
        int[] fitted = MediaProtocol.fitDimensions(src[0],src[1],VIDEO_GENERATION.contains(task));
        if (fitted==null) throw new IOException("无法读取素材尺寸");
        a.runOnUiThread(() -> {
          if (!dimensionFitCurrent(request,task,d,profile,slot,asset)) return;
          d.width = Integer.toString(fitted[0]); d.height = Integer.toString(fitted[1]);
          a.renderPreservingScroll();
          a.toast("已按素材比例填写 "+d.width+" × "+d.height+"（原尺寸 "+src[0]+" × "+src[1]+"）");
        });
      } catch (Exception e) {
        a.runOnUiThread(() -> {
          if (dimensionFitCurrent(request,task,d,profile,slot,asset))
            a.toast("无法读取素材尺寸，请检查图片或视频格式");
        });
      }
    });
  }
  void dimensions(LinearLayout form,String task,Draft d) {
    if (d.width.isEmpty()) { d.width = VIDEO_GENERATION.contains(task) ? "832" : "1024";
      d.height = VIDEO_GENERATION.contains(task) ? "480" : "1024"; }
    a.eyebrow(form,"尺寸 / 32 的倍数 · ≤125 万像素");
    String[] ids = {"768×896","832×1408","1024×1024","832×480","512×320","512×896"};
    ui.choices(form,ids,d.width+"×"+d.height,v -> {
      dimensionFitRequest++; String[] wh=v.split("×"); d.width=wh[0]; d.height=wh[1]; a.renderPreservingScroll();
    });
    LinearLayout row=a.horizontal();
    LinearLayout w=a.vertical(), h=a.vertical();
    row.addView(w,new LinearLayout.LayoutParams(0,-2,1));
    row.addView(h,new LinearLayout.LayoutParams(0,-2,1));
    ui.edit(w,d.width,"宽度",false,v -> { if (!d.width.equals(v)) dimensionFitRequest++; d.width=v; }).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    ui.edit(h,d.height,"高度",false,v -> { if (!d.height.equals(v)) dimensionFitRequest++; d.height=v; }).setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
    form.addView(row);
    List<String> sourceSlots = dimensionSourceSlots(task,d);
    if (!sourceSlots.isEmpty())
      ui.button(form,sourceSlots.contains("video") ? "按素材比例自动填写" : "按原图比例自动填写",() -> matchSourceDimensions(task,d));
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
  // Keep the compose pane's existing palette and use real 48dp controls even in dense rows.
  LinearLayout mediaCard() {
    LinearLayout card=a.vertical(); a.pad(card,8);
    card.setBackground(a.shape(BG,12,true));
    return card;
  }
  int formWidthDp() {
    var dm=a.getResources().getDisplayMetrics();
    return Math.min(680,(int)(dm.widthPixels/dm.density))-88;
  }
  TextView action(String title,String description,boolean danger,Runnable run) {
    TextView button=a.text(title,13,danger?CORAL:INK,true);
    button.setGravity(Gravity.CENTER);
    button.setPadding(a.dp(5),0,a.dp(5),0);
    button.setMinWidth(a.dp(48));
    a.touch(button,0xff213643,8,run);
    button.setContentDescription(description);
    return button;
  }
  void actions(LinearLayout parent,TextView... buttons) {
    LinearLayout row=a.horizontal();
    for (int i=0;i<buttons.length;i++) {
      LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-2,a.dp(48));
      if (i>0) p.leftMargin=a.dp(4);
      row.addView(buttons[i],p);
    }
    parent.addView(row,new LinearLayout.LayoutParams(-1,-2));
  }
  void remove(Draft d,String slot) {
    a.app.cancelInlineExtraction(d,slot);
    d.slots.remove(slot); d.consent=false; if(slot.equals("audio")){d.voiceId="";d.promptText="";} a.renderPreservingScroll();
  }
  void referenceSection(LinearLayout parent,String task,Draft d,List<String> keys) {
    LinearLayout card=mediaCard(), header=a.horizontal();
    List<String> filled=keys.stream().filter(d.slots::containsKey).toList();
    TextView count=a.text("参考图 · "+filled.size()+" / "+keys.size(),13,INK,true);
    header.addView(count,new LinearLayout.LayoutParams(0,-2,1));
    TextView add=action("添加图片","批量添加参考图",false,() -> a.inputsUi.pickReferences(task));
    TextView photo=action("拍照","拍摄参考图",false,() -> a.inputsUi.cameraReference(task));
    add.setEnabled(filled.size()<keys.size()); photo.setEnabled(add.isEnabled());
    if (!add.isEnabled()) {add.setAlpha(.45f); photo.setAlpha(.45f);}
    header.addView(add,new LinearLayout.LayoutParams(-2,a.dp(48)));
    LinearLayout.LayoutParams photoParams=new LinearLayout.LayoutParams(-2,a.dp(48));
    photoParams.leftMargin=a.dp(4);header.addView(photo,photoParams);
    card.addView(header);
    card.addView(a.text("多选批量导入 · 也可从外部 App 分享",11,MUTED,false));
    List<File> files=filled.stream().map(k -> d.slots.get(k).file()).toList();
    int tileHeight=Math.max(56,Math.min(120,(formWidthDp()-16-12)/3));
    for (int base=0;base<filled.size();base+=3) {
      a.gap(card,8);
      LinearLayout row=a.horizontal(); row.setGravity(Gravity.TOP);
      for (int col=0;col<3;col++) {
        int index=base+col;
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,-2,1);
        if (col>0) params.leftMargin=a.dp(6);
        if (index>=filled.size()) {row.addView(new View(a),params);continue;}
        String slot=filled.get(index); MediaPayload.Slot value=d.slots.get(slot);
        LinearLayout tile=a.vertical();
        tile.setBackground(a.shape(SURFACE,10,true));
        LinearLayout tileHeader=a.horizontal();
        ImageView image=a.imageView(value.file(),480);
        image.setContentDescription("全屏查看参考图 "+(index+1));
        image.setOnClickListener(v -> a.showImages(files,index));
        TextView number=a.text("#"+(index+1),11,INK,true);
        number.setPadding(a.dp(4),0,0,0);
        tileHeader.addView(number,new LinearLayout.LayoutParams(0,-2,1));
        TextView clear=action("×","移除参考图 "+(index+1),true,() -> {
          removeReference(task,d,slot);a.renderPreservingScroll();
        });
        tileHeader.addView(clear,new LinearLayout.LayoutParams(a.dp(48),a.dp(48)));
        tile.addView(tileHeader);
        tile.addView(image,new LinearLayout.LayoutParams(-1,a.dp(tileHeight)));
        TextView size=a.text(UiKit.bytes(value.file().length()),11,MUTED,false);
        size.setGravity(Gravity.CENTER);size.setSingleLine(true);size.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(size);
        tile.addView(action("替换","替换参考图 "+(index+1),false,() -> a.inputsUi.sources(task,slot)),
            new LinearLayout.LayoutParams(-1,a.dp(48)));
        row.addView(tile,params);
      }
      card.addView(row,new LinearLayout.LayoutParams(-1,-2));
    }
    parent.addView(card,new LinearLayout.LayoutParams(-1,-2));a.gap(parent,10);
  }
  void pairedImages(LinearLayout parent,String task,Draft d,List<String> slots) {
    for (int base=0;base<slots.size();base+=2) {
      LinearLayout row=a.horizontal(); row.setGravity(Gravity.TOP);
      for (int i=base;i<Math.min(base+2,slots.size());i++) {
        String slot=slots.get(i);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);
        if(i>base)p.leftMargin=a.dp(8);
        row.addView(imageCard(task,d,slot,true),p);
      }
      parent.addView(row,new LinearLayout.LayoutParams(-1,-2));a.gap(parent,10);
    }
  }
  LinearLayout imageCard(String task,Draft d,String slot,boolean paired) {
    LinearLayout card=mediaCard();
    if (paired) a.pad(card,6);
    MediaPayload.Slot value=d.slots.get(slot);
    String name=slotLabel(slot);
    TextView title=a.text(name,13,INK,true);
    if (value==null) {
      card.addView(title);
      actions(card,action("添加","添加"+name,false,() -> a.inputsUi.sources(task,slot)));
      return card;
    }
    ImageView image=a.imageView(value.file(),480);
    TextView size=a.text(UiKit.bytes(value.file().length()),12,MUTED,false);
    if (paired) {
      card.addView(title); a.gap(card,4);
      LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(a.dp(76),a.dp(76));
      p.gravity=Gravity.CENTER_HORIZONTAL;
      card.addView(image,p); card.addView(size);
      actions(card,action("替换","替换"+name,false,() -> a.inputsUi.sources(task,slot)),
          action("移除","移除"+name,true,() -> remove(d,slot)));
    } else {
      LinearLayout row=a.horizontal(), info=a.vertical();
      row.addView(image,new LinearLayout.LayoutParams(a.dp(76),a.dp(76)));
      LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.leftMargin=a.dp(8);
      info.addView(title);info.addView(size);
      actions(info,action("替换","替换"+name,false,() -> a.inputsUi.sources(task,slot)),
          action("移除","移除"+name,true,() -> remove(d,slot)));
      row.addView(info,p);card.addView(row);
    }
    return card;
  }
  void input(LinearLayout parent,String task,Draft d,String slot) {
    String mime=slotMime(slot),name=slotLabel(slot);
    if (mime.startsWith("image")) {
      parent.addView(imageCard(task,d,slot,false),new LinearLayout.LayoutParams(-1,-2));a.gap(parent,10);return;
    }
    MediaPayload.Slot value=d.slots.get(slot);
    LinearLayout card=mediaCard();
    TextView title=a.text(name,13,INK,true);
    if (value==null) {
      LinearLayout row=a.horizontal();
      row.addView(title,new LinearLayout.LayoutParams(0,-2,1));
      row.addView(action("选择 / 导入","选择 / 导入"+name,false,() -> a.inputsUi.sources(task,slot)));
      card.addView(row);
    } else if (mime.startsWith("video")) {
      LinearLayout row=a.horizontal(), info=a.vertical();
      ImageView thumbnail=new ImageView(a);
      thumbnail.setBackground(a.shape(0xff0b171f,10,false));thumbnail.setClipToOutline(true);
      thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
      thumbnail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
      row.addView(thumbnail,new LinearLayout.LayoutParams(a.dp(92),a.dp(92)));
      info.addView(title);
      TextView meta=a.text("读取视频信息… · "+UiKit.bytes(value.file().length()),12,MUTED,false); info.addView(meta);
      var limits=MediaProtocol.videoLimitsForTask(a.app.mediaCatalog,task,d.mode);
      a.app.io.execute(() -> {
        try {
          MediaProcessor.VideoMeta m=MediaProcessor.probeVideo(a,value.file());
          Bitmap bitmap=MediaProcessor.videoThumbnail(value.file(),480);
          a.runOnUiThread(() -> {
            thumbnail.setImageBitmap(bitmap);
            meta.setText(String.format(Locale.ROOT,"%d×%d · %.1fs · %s",m.width(),m.height(),m.durationMs()/1000d,UiKit.bytes(m.sizeBytes())));
            if (m.durationMs()>limits.durationMs() || m.estimatedFrames()>limits.frames() ||
                (long)m.width()*m.height()>limits.pixels() || Math.max(m.width(),m.height())>limits.edge() ||
                m.sizeBytes()>MediaPayload.MAX_VIDEO) {
              meta.setTextColor(CORAL);
              meta.append(" · 建议裁剪 / 压缩");
            }
          });
        } catch(Exception e) { a.runOnUiThread(() -> meta.setText(String.format(Locale.ROOT,"无法读取视频信息 · %s",UiKit.bytes(value.file().length())))); }
      });
      TextView trim=action("裁剪","裁剪 / 压缩视频",false,() -> VideoTrimDialog.open(a,value.file(),
          MediaProtocol.videoLimitsForTask(a.app.mediaCatalog,task,d.mode),
          f -> { a.app.cancelInlineExtraction(d,slot);d.slots.put(slot,new MediaPayload.Slot(f,"video/mp4"));d.consent=false;a.renderPreservingScroll(); }));
      TextView replace=action("替换","替换"+name,false,() -> a.inputsUi.sources(task,slot));
      TextView clear=action("移除","移除"+name,true,() -> remove(d,slot));
      // Very narrow phones keep all three touch targets in one row below the preview.
      boolean inline=formWidthDp()>=16+92+8+3*48+2*4;
      if (inline) actions(info,trim,replace,clear);
      LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.leftMargin=a.dp(8);
      row.addView(info,p);card.addView(row);
      if (!inline) {a.gap(card,4);actions(card,trim,replace,clear);}
    } else {
      card.addView(title);a.players.audio(card,value.file());
      card.addView(a.text(UiKit.bytes(value.file().length()),12,MUTED,false));
      actions(card,action("替换","替换"+name,false,() -> a.inputsUi.sources(task,slot)),
          action("移除","移除"+name,true,() -> remove(d,slot)));
    }
    if (mime.startsWith("video")) inlineExtraction(card,task,d,slot);
    parent.addView(card,new LinearLayout.LayoutParams(-1,-2));a.gap(parent,10);
  }
  void inlineExtraction(LinearLayout card,String task,Draft draft,String slot) {
    PrismApp.InlineExtraction state=draft.extraction(slot);
    a.gap(card,6);
    LinearLayout row=a.horizontal();row.setGravity(Gravity.CENTER_VERTICAL);
    EditText input=a.field(state.text,"粘贴抖音分享链接直接提取",false);
    input.setSingleLine(true);
    input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
    input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
    input.setContentDescription("抖音分享链接 · "+slotLabel(slot));
    UiKit.watch(input,text->state.text=text);
    row.addView(input,new LinearLayout.LayoutParams(0,-2,1));
    Runnable submit=()->{
      if(state.attempt!=null) {a.app.cancelInlineExtraction(draft,slot);a.renderPreservingScroll();}
      else a.app.startInlineExtraction(task,slot);
    };
    TextView button=action("提取","提取抖音视频",false,submit);
    row.addView(button,new LinearLayout.LayoutParams(-2,a.dp(48)));
    input.setOnEditorActionListener((v,id,event)->{
      if(id==android.view.inputmethod.EditorInfo.IME_ACTION_GO && state.attempt==null){submit.run();return true;}
      return false;
    });
    card.addView(row);
    TextView detail=a.text("",12,MUTED,false);
    ProgressBar progress=new ProgressBar(a,null,android.R.attr.progressBarStyleHorizontal);
    progress.setMax(100);progress.setContentDescription("视频提取进度");
    card.addView(detail);card.addView(progress,new LinearLayout.LayoutParams(-1,a.dp(8)));
    Runnable update=()->{
      boolean busy=state.attempt!=null, failed=state.status.equals("failed");
      button.setText(busy?"取消":"提取");
      button.setContentDescription(busy?"取消视频提取":"提取抖音视频");
      input.setEnabled(!busy);
      String message=failed?TaskFailure.withCode(state.errorMessage,state.errorCode):
          state.status.equals("cancelled")?"已取消":busy?
          state.status.equals("downloading")?String.format(Locale.ROOT,"下载中 · %.1f%s",
              state.done/1048576d,state.total>0?String.format(Locale.ROOT," / %.1f MiB · %d%%",
                  state.total/1048576d,Math.min(100,state.done*100/state.total)):" MiB"):
              "正在提取抖音视频…":"";
      detail.setText(message);detail.setTextColor(failed?CORAL:MUTED);
      detail.setVisibility(message.isEmpty()?View.GONE:View.VISIBLE);
      progress.setVisibility(busy?View.VISIBLE:View.GONE);
      boolean known=state.status.equals("downloading")&&state.total>0;
      progress.setIndeterminate(!known);
      if(known)progress.setProgress((int)Math.min(100,state.done*100/state.total));
    };
    a.liveProgress.add(update);update.run();
  }
  void submit(String task,Draft d) {
    boolean clone=task.equals("tts") && d.cloneVoice;
    boolean studio=task.equals("video.studio") || clone;
    if (a.app.preview) { a.toast("请退出界面预览后提交真实任务"); return; }
    if (studio && (!d.consent || !a.app.hasToken("studio"))) { a.toast("请确认素材授权并配置高级视频工坊密钥"); return; }
    if (!studio && !a.app.hasToken("media")) { a.toast("请先配置媒体工坊密钥"); return; }
    if (!studio && d.profile.isBlank()) { a.toast("请选择模型"); return; }
    if(clone && d.promptText.length()>1000){a.toast("参考音频原文最多 1000 字");return;}
    if (task.equals("tts") && d.prompt.length()>500) { a.toast("朗读文本最多 500 字"); return; }
    for (String slot:required(task,d)) if(!d.slots.containsKey(slot)) { a.toast("请添加"+slotLabel(slot)); return; }
    if ((GENERATION.contains(task) || task.equals("tts") || task.equals("segment") || studio && d.mode.equals("wan_refine")) && d.prompt.isBlank()) {
      a.toast("请输入提示词"); return;
    }
    boolean h3 = MediaProtocol.supportsH3Loras(task,d.profile);
    if (h3 && !MediaProtocol.validH3Loras(d.loras)) { a.toast("请检查 H3 LoRA 权重（0.0–2.0）"); return; }
    JSONObject job=new JSONObject();
    try {
      if (clone) {
        job.put("task","audio.clone").put("consent",true);
        if(!d.promptText.isBlank()) job.put("prompt_text",d.promptText);
      } else if (studio) {
        job.put("task","video.studio").put("mode",d.mode).put("algorithm",d.algorithm).put("variant",d.variant)
           .put("consent",true).put("upscale",d.upscale || d.mode.equals("upscale"));
      } else job.put("capability",task).put("profile",d.profile);
      if (h3 && !d.loras.isEmpty()) job.put("loras", MediaProtocol.toLorasJson(d.loras));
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
      if(task.equals("tts") && !clone && !d.voice.isBlank()) job.put("voice",d.voice);
    } catch(Exception e) { a.toast("请检查尺寸、帧数和随机种子"); return; }
    Map<String,MediaPayload.Slot> snapshot=new LinkedHashMap<>();
    for(String slot:allowed(task,d)) if(d.slots.containsKey(slot)) snapshot.put(slot,d.slots.get(slot));
    boolean upscale=GENERATION.contains(task)&&d.upscale;
    String upscaleMode=d.upscaleMode;
    var limits=MediaProtocol.videoLimitsForTask(a.app.mediaCatalog,task,d.mode);
    long binaryBudget=Math.min(MediaPayload.MAX_BINARY,MediaProtocol.maxBodyBytes(a.app.mediaCatalog)*3/4-1024);
    a.launchGateway(() -> a.app.submitPreparedMediaJob(job,snapshot,studio,upscale,upscaleMode,limits,binaryBudget));
    if(studio && a.app.submitting) d.consent=false;
  }
}
