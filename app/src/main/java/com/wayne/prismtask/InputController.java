package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.Manifest;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.widget.*;
import androidx.activity.result.*;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.FileProvider;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import com.wayne.prismtask.WorkflowDrafts.NamedImage;

/** Activity-result and external share routing. All URI data is staged privately before use. */
final class InputController {
  final MainActivity a;
  final ActivityResultLauncher<String[]> pick, pickManyReferences, pickManyWorkflow, pickManyVoices;
  private static final String REFERENCE_GROUP="reference-group";
  final ActivityResultLauncher<Uri> photo, movie;
  final ActivityResultLauncher<String> audioExport, videoExport;
  final ActivityResultLauncher<String> permission;
  String task="", slot="", mime="";
  File capture, exporting;
  boolean busy;
  Runnable permitted;
  AudioRecorder recorder;
  AlertDialog recording;
  MediaPlayerViews preview;
  InputController(MainActivity a) {
    this.a=a;
    pick=a.registerForActivityResult(new ActivityResultContracts.OpenDocument(),uri->{
      if(uri!=null) receive(List.of(uri),mime,task,slot);
      else if ("workflow".equals(task)) a.app.workflows.imageReceiver = null;
    });
    pickManyReferences=a.registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(),uris->{
      if(!uris.isEmpty()) receive(uris,mime,task,slot);
    });
    pickManyWorkflow=a.registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(),this::receiveWorkflowImages);
    pickManyVoices=a.registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(),this::receiveVoices);
    photo=a.registerForActivityResult(new ActivityResultContracts.TakePicture(),ok->cameraResult(ok));
    movie=a.registerForActivityResult(new ActivityResultContracts.CaptureVideo(),ok->cameraResult(ok));
    audioExport=a.registerForActivityResult(new ActivityResultContracts.CreateDocument("audio/*"),this::save);
    videoExport=a.registerForActivityResult(new ActivityResultContracts.CreateDocument("video/mp4"),this::save);
    permission=a.registerForActivityResult(new ActivityResultContracts.RequestPermission(),ok->{
      Runnable r=permitted; permitted=null;
      if(ok && r!=null)r.run(); else if(!ok)a.toast("未授予麦克风权限");
    });
  }
  void restore(Bundle b) {
    if(b==null)return;
    task=b.getString("inputTask",""); slot=b.getString("inputSlot",""); mime=b.getString("inputMime","");
    capture=a.privateImage(b.getString("capturePath",""));
    exporting=a.privateImage(b.getString("mediaExport",""));
  }
  void state(Bundle b) {
    b.putString("inputTask",task); b.putString("inputSlot",slot); b.putString("inputMime",mime);
    if(capture!=null)b.putString("capturePath",capture.getAbsolutePath());
    if(exporting!=null)b.putString("mediaExport",exporting.getAbsolutePath());
  }
  void mic(Runnable go) {
    if(a.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)go.run();
    else { permitted=go; permission.launch(Manifest.permission.RECORD_AUDIO); }
  }
  void pickVoices() {
    if (busy || a.app.voiceLibrary == null) return;
    pickManyVoices.launch(new String[]{"audio/*", "video/webm", "application/octet-stream"});
  }
  private void receiveVoices(List<Uri> uris) {
    if (uris.isEmpty() || busy || a.app.voiceLibrary == null) return;
    busy=true;
    VoiceLibrary library=a.app.voiceLibrary;
    a.app.io.execute(()->{
      int done=0, failed=0;
      for (Uri uri:uris) {
        File temp=null;
        try {
          String name=displayName(uri);
          String mime=voiceMime(a.getContentResolver().getType(uri),name);
          if (!VoiceLibrary.isAudioMime(mime)) throw new IOException();
          temp=File.createTempFile("voice-import-", ".tmp", a.getCacheDir());
          MediaProcessor.copyUriBounded(a,uri,temp,VoiceLibrary.MAX_AUDIO);
          library.add(VoiceLibrary.defaultName(name),"",mime,temp);
          done++;
        } catch(Exception e) { failed++; }
        finally { if(temp!=null)temp.delete(); }
      }
      int count=done, errors=failed;
      a.runOnUiThread(()->{busy=false;a.toast("已导入 "+count+" 个音色"+(errors>0?"，"+errors+" 个失败":""));a.renderPreservingScroll();});
    });
  }
  static String voiceMime(String mime, String name) {
    String low=name==null?"":name.toLowerCase(Locale.ROOT);
    String known = low.endsWith(".webm") ? "audio/webm" : MediaProcessor.normalizeMime(null,name);
    return VoiceLibrary.isAudioMime(known) ? known : MediaProcessor.normalizeMime(mime,name);
  }
  void pickReferences(String task) {
    if(busy){a.toast("正在导入素材，请稍后");return;}
    if(MediaStudioSection.emptyReferenceSlots(task,a.app.mediaDraft.draft(task)).isEmpty())return;
    this.task=task;this.slot=REFERENCE_GROUP;this.mime="image/*";
    pickManyReferences.launch(new String[]{mime});
  }
  void cameraReference(String task) {
    List<String> free=MediaStudioSection.emptyReferenceSlots(task,a.app.mediaDraft.draft(task));
    if(!free.isEmpty())camera(task,free.get(0),"image/*");
  }
  void sources(String task,String slot) {
    String mime=MediaStudioSection.slotMime(slot);
    String[] choices=mime.startsWith("image")?new String[]{"相册 / 文件多选","实时拍照","外部 App 分享导入"}:
        mime.startsWith("audio")?new String[]{"选择音频文件","应用内录音","外部 App 分享导入"}:
        new String[]{"相册 / 文件选择","实时录像","抖音链接提取","外部 App 分享导入"};
    UiKit.showModal(new AlertDialog.Builder(a).setTitle("添加"+MediaStudioSection.slotLabel(slot)).setItems(choices,(dialog,n)->{
      if(busy){a.toast("正在导入素材，请稍后");return;}
      this.task=task;this.slot=slot;this.mime=mime;
      if(n==0 && mime.startsWith("image")) pickManyReferences.launch(new String[]{mime});
      else if(n==0) pick.launch(mime.startsWith("audio")?new String[]{mime,"video/webm","application/octet-stream"}:new String[]{mime});
      else if(n==1 && mime.startsWith("audio")) record(file->attach(task,slot,new MediaPayload.Slot(file,"audio/wav")));
      else if(n==1) camera(task,slot,mime);
      else if(n==2 && mime.startsWith("video")) douyin("",task,slot);
      else a.toast("在其他 App 的分享菜单中选择 Prism Task");
    }).setNegativeButton("取消",null));
  }
  void camera(String task,String slot,String type) {
    if(busy)return;
    this.task=task;this.slot=slot;this.mime=type;
    try {
      File dir=new File(a.getCacheDir(),"camera"); if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException();
      capture=File.createTempFile("capture-",type.startsWith("video")?".mp4":".jpg",dir);
      Uri uri=FileProvider.getUriForFile(a,a.getPackageName()+".files",capture);
      if(type.startsWith("video"))movie.launch(uri); else photo.launch(uri);
    }catch(Exception e){
      if ("workflow".equals(task)) a.app.workflows.imageReceiver = null;
      if (capture != null) { capture.delete(); capture = null; }
      a.toast("此设备没有可用的相机应用");
    }
  }
  void cameraResult(boolean ok) {
    File f=capture;capture=null;
    if(f==null)return;
    if(!ok||f.length()==0){f.delete();if(task.equals("workflow"))a.app.workflows.imageReceiver=null;return;}
    if(task.equals("workflow")) { workflowFile(f); return; }
    if(task.equals("codex")) {
      a.app.importImages(List.of(FileProvider.getUriForFile(a,a.getPackageName()+".files",f)));
    } else attach(task,slot,new MediaPayload.Slot(f,mime.startsWith("video")?"video/mp4":"image/jpeg"));
  }
  void workflowImage(boolean useCamera, Consumer<File> receiver) {
    if (busy || a.app.workflows.preparing) { a.toast("正在导入素材，请稍后"); return; }
    a.app.workflows.imageReceiver = receiver;
    task = "workflow"; slot = "image"; mime = "image/*";
    if (useCamera) camera(task, slot, mime);
    else pick.launch(new String[]{"image/*"});
  }

  void workflowImages(int maxCount, Consumer<List<NamedImage>> receiver) {
    WorkflowDrafts work = a.app.workflows;
    if (busy || work.preparing) { a.toast("正在导入素材，请稍后"); return; }
    if (maxCount <= 0) { a.toast("已达到可添加的图片数量"); return; }
    work.imagesReceiver = receiver;
    work.imageMaxCount = maxCount;
    try { pickManyWorkflow.launch(new String[]{"image/*"}); }
    catch (RuntimeException e) {
      work.imagesReceiver = null; work.imageMaxCount = 0;
      a.toast("此设备没有可用的文件选择器");
    }
  }

  private void receiveWorkflowImages(List<Uri> uris) {
    PrismApp app = a.app;
    WorkflowDrafts work = app.workflows;
    Consumer<List<NamedImage>> receiver = work.imagesReceiver;
    int limit = Math.min(work.imageMaxCount, uris.size());
    work.imagesReceiver = null; work.imageMaxCount = 0;
    if (receiver == null || limit <= 0) return;
    work.preparing = true;
    app.emit("workflow");
    app.io.execute(() -> {
      List<NamedImage> images = new ArrayList<>();
      File dir = new File(app.getCacheDir(), "shared");
      for (Uri uri : uris.subList(0, limit)) {
        File source = null, dest = null;
        try {
          if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException();
          String filename = queryDisplayName(uri);
          source = File.createTempFile("character-import-", ".img", dir);
          MediaProcessor.copyUriBounded(app, uri, source, 64L * 1048576);
          dest = File.createTempFile("character-", ".jpg", dir);
          MediaProcessor.prepareImageForMedia(app, source, MediaProcessor.MEDIA_PIXELS, MediaProcessor.MEDIA_EDGE, dest);
          images.add(new NamedImage(filename, dest));
          dest = null; // Ownership passes to the workflow receiver.
        } catch (Exception e) {
          if (dest != null) dest.delete();
        } finally { if (source != null) source.delete(); }
      }
      app.main.post(() -> {
        work.preparing = false;
        if (images.isEmpty()) app.error("图片导入失败，请重新选择");
        else {
          receiver.accept(List.copyOf(images));
          if (images.size() < uris.size()) app.error("已导入 " + images.size() + " 张图片，跳过超出数量限制或无法读取的图片");
        }
        app.emit("workflow");
      });
    });
  }

  private void workflowFile(File source) {
    Consumer<File> receiver = a.app.workflows.imageReceiver;
    a.app.workflows.imageReceiver = null;
    if (receiver == null) { source.delete(); return; }
    PrismApp app = a.app;
    app.workflows.preparing = true;
    app.emit("workflow");
    app.io.execute(() -> {
      File dest = null;
      try {
        File dir = new File(a.getCacheDir(), "shared");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException();
        dest = File.createTempFile("character-", ".jpg", dir);
        MediaProcessor.prepareImageForMedia(app, source, MediaProcessor.MEDIA_PIXELS, MediaProcessor.MEDIA_EDGE, dest);
        File result = dest;
        app.main.post(() -> {
          app.workflows.preparing = false;
          receiver.accept(result);
          app.emit("workflow");
        });
      } catch (Exception e) {
        if (dest != null) dest.delete();
        app.main.post(() -> {
          app.workflows.preparing = false;
          app.error("图片导入失败，请重新选择");
          app.emit("workflow");
        });
      } finally { source.delete(); }
    });
  }
  void consume(Intent intent) {
    if(intent==null || !Set.of(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE).contains(intent.getAction()==null?"":intent.getAction()))return;
    String type=intent.getType()==null?"":intent.getType();
    CharSequence sharedText=intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
    String text=sharedText==null?null:sharedText.toString();
    List<Uri> uris=new ArrayList<>();
    if(Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
      ArrayList<Uri> list=intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
      if(list!=null)uris.addAll(list);
    } else {
      Uri uri=intent.getParcelableExtra(Intent.EXTRA_STREAM); if(uri!=null)uris.add(uri);
    }
    if(uris.isEmpty()&&intent.getClipData()!=null)for(int i=0;i<intent.getClipData().getItemCount();i++){
      Uri uri=intent.getClipData().getItemAt(i).getUri(); if(uri!=null)uris.add(uri);
    }
    // Clear the activity's copy immediately, without revoking temporary URI grants before staging.
    intent.removeExtra(Intent.EXTRA_STREAM);intent.removeExtra(Intent.EXTRA_TEXT);intent.setClipData(null);intent.setAction(null);
    if(type.equals("text/plain")&&text!=null) {
      String incoming=text;
      if(UiRules.hasDouyinUrl(text)) UiKit.showModal(new AlertDialog.Builder(a).setTitle("检测到抖音链接")
          .setItems(new String[]{"提取视频","填入提示词"},(d,i)->{
            if(i==0)douyin(incoming,"extend_video","video");else fillPrompt(incoming);
          }).setNegativeButton("取消",null));
      else fillPrompt(text);
      return;
    }
    if(uris.isEmpty())return;
    String target, targetSlot;
    if(type.startsWith("audio/")) { target="asr";targetSlot="audio"; }
    else if(type.startsWith("video/")) {
      target=MediaStudioSection.allowed(a.app.mediaDraft.task,a.app.mediaDraft.draft()).contains("video")?
          a.app.mediaDraft.task:"extend_video";targetSlot="video";
    } else if(type.startsWith("image/")) {
      if(a.app.engine.equals("codex")) { target="codex";targetSlot="image"; }
      else {
        target=a.app.mediaDraft.task;
        targetSlot=MediaStudioSection.allowed(target,a.app.mediaDraft.draft()).stream()
            .filter(s->MediaStudioSection.slotMime(s).startsWith("image")&&!a.app.mediaDraft.draft().slots.containsKey(s))
            .findFirst().orElse("");
        if(targetSlot.isEmpty()){
          target=uris.size()>1?"reference_video":"image_to_image";targetSlot=uris.size()>1?"ref0":"image";
          if(uris.size()>1)a.app.mediaDraft.draft(target).profile="h3";
        }
      }
    } else { a.toast("不支持此分享类型");return; }
    receive(uris,type,target,targetSlot);
  }
  void fillPrompt(String text) {
    switch(a.app.engine) {
      case "media" -> a.app.mediaDraft.draft().prompt=text;
      case "llm" -> a.app.llmDraft.prompt=text;
      default -> a.app.prompt=text;
    }
    a.navigate("studio");
  }
  void receive(List<Uri> uris,String type,String target,String targetSlot) {
    if(busy){a.toast("正在导入素材，请稍后");return;}
    if (target.equals("workflow")) {
      PrismApp app = a.app;
      if (uris.isEmpty()) return;
      app.workflows.preparing = true;
      app.emit("workflow");
      app.io.execute(() -> {
        File temp = null;
        try {
          File dir = new File(app.getCacheDir(), "shared");
          if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException();
          temp = File.createTempFile("character-import-", ".img", dir);
          MediaProcessor.copyUriBounded(app, uris.get(0), temp, 64L * 1048576);
          File copied = temp;
          app.main.post(() -> workflowFile(copied));
        } catch (Exception e) {
          if (temp != null) temp.delete();
          app.main.post(() -> {
            app.workflows.preparing = false;
            app.workflows.imageReceiver = null;
            app.error("图片读取失败，请重新选择");
            app.emit("workflow");
          });
        }
      });
      return;
    }
    List<String> destinationSlots=new ArrayList<>();
    if(!target.equals("codex")){
      var draft=a.app.mediaDraft.draft(target);
      if(REFERENCE_GROUP.equals(targetSlot)) {
        destinationSlots.addAll(MediaStudioSection.emptyReferenceSlots(target,draft));
        if(destinationSlots.isEmpty()){a.toast("参考图已满");return;}
      } else {
        if(type.startsWith("image"))destinationSlots.addAll(MediaStudioSection.imageDestinationSlots(target,draft,targetSlot));
        else destinationSlots.add(targetSlot);
        if(destinationSlots.isEmpty()){a.toast("当前任务没有可用的图片位置");return;}
      }
    }
    busy=true;
    a.app.io.execute(()->{
      List<MediaPayload.Slot> copied=new ArrayList<>();
      try {
        File directory=new File(a.getCacheDir(),"shared");
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException();
        int limit=target.equals("codex")?uris.size():Math.min(destinationSlots.size(),uris.size());
        for(int i=0;i<limit;i++){
          Uri uri=uris.get(i);
          if(uri==null||!"content".equals(uri.getScheme()))throw new IOException();
          String actual=type.startsWith("audio")?voiceMime(a.getContentResolver().getType(uri),displayName(uri)):MediaProcessor.normalizeMime(a.getContentResolver().getType(uri),displayName(uri));
          if(actual.equals("application/octet-stream"))actual=type;
          if(!actual.startsWith(type.split("/")[0]+"/")||actual.endsWith("/*"))throw new IOException();
          String ext=switch(actual){
            case "image/jpeg"->".jpg";case "image/png"->".png";case "image/webp"->".webp";case "image/gif"->".gif";
            case "audio/wav"->".wav";case "audio/mpeg"->".mp3";case "audio/flac"->".flac";
            case "audio/mp4"->".m4a";case "audio/aac"->".aac";case "audio/ogg"->".ogg";case "audio/amr"->".amr";
            case "audio/webm","video/webm"->".webm";case "video/quicktime"->".mov";case "video/mp4"->".mp4";
            default->".bin";
          };
          File dest=File.createTempFile("import-",ext,directory);
          try { MediaProcessor.copyUriBounded(a,uri,dest,actual.startsWith("video")?1024L*1048576:
              actual.startsWith("audio")?48L*1048576:target.equals("codex")?Api.MAX_IMAGE:64L*1048576); }
          catch(Exception e){dest.delete();throw e;}
          copied.add(new MediaPayload.Slot(dest,actual));
        }
        a.runOnUiThread(()->{
          busy=false;
          if(target.equals("codex")){
            a.app.setEngine("codex");
            a.app.importImages(copied.stream().map(s->FileProvider.getUriForFile(a,a.getPackageName()+".files",s.file())).toList());
            a.navigate("studio");
          }else {
            var draft=a.app.mediaDraft.draft(target);
            int count=copied.size();
            if(REFERENCE_GROUP.equals(targetSlot)) {
              // Re-evaluate available capacity on the UI thread: the draft may have changed while copying.
              count=MediaStudioSection.appendReferences(target,draft,copied);
              for(int i=count;i<copied.size();i++)copied.get(i).file().delete();
            } else {
              // The task profile or occupied slots may change during I/O. Never overwrite
              // a newly populated overflow slot, or attach images to an obsolete profile.
              List<String> current=type.startsWith("image")?
                  MediaStudioSection.imageDestinationSlots(target,draft,targetSlot):destinationSlots;
              count=Math.min(count,current.size());
              for(int i=0;i<count;i++)draft.slots.put(current.get(i),copied.get(i));
              for(int i=count;i<copied.size();i++)copied.get(i).file().delete();
              if(count>0){
                draft.consent=false;
                if(target.equals("tts") && targetSlot.equals("audio")){
                  draft.voiceId="";draft.promptText="";draft.audioName=VoiceLibrary.defaultName(displayName(uris.get(0)));
                }
              }
            }
            showTask(target);
            if(count<uris.size())a.toast("已导入当前任务支持的素材数量");
          }
        });
      }catch(Exception e){
        copied.forEach(s->s.file().delete());
        a.runOnUiThread(()->{busy=false;a.toast("素材导入失败，请检查格式和大小");a.renderPreservingScroll();});
      }
    });
  }
  String displayName(Uri uri){
    String name=queryDisplayName(uri);
    return name==null?uri.getLastPathSegment():name;
  }
  private String queryDisplayName(Uri uri){
    try(android.database.Cursor cursor=a.getContentResolver().query(uri,
        new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)){
      if(cursor!=null&&cursor.moveToFirst())return cursor.getString(0);
    }catch(RuntimeException ignored){}
    return null;
  }
  void showTask(String task) {
    a.app.mediaDraft.task=task;a.app.setEngine("media");a.navigate("studio");
  }
  void attach(String task,String slot,MediaPayload.Slot value) {
    var d=a.app.mediaDraft.draft(task);
    d.slots.put(slot,value);d.consent=false;
    if(task.equals("tts") && slot.equals("audio")){d.voiceId="";d.promptText="";d.audioName="新音色";}
    showTask(task);
  }
  void relay(File file,String task,String slot) {
    // Copy so deleting the originating history item cannot invalidate the new draft.
    a.app.io.execute(()->{
      try{
        File dir=new File(a.getCacheDir(),"shared");dir.mkdirs();
        String type=MediaProcessor.normalizeMime(null,file.getName());
        File f=File.createTempFile("relay-",file.getName().substring(file.getName().lastIndexOf('.')),dir);
        java.nio.file.Files.copy(file.toPath(),f.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        a.runOnUiThread(()->attach(task,slot,new MediaPayload.Slot(f,type)));
      }catch(Exception e){a.runOnUiThread(()->a.toast("无法读取产物"));}
    });
  }
  void douyin(String text,String task,String slot) {
    LinearLayout body=a.vertical();a.pad(body,20);
    EditText input=new UiKit(a).edit(body,text,"粘贴抖音分享内容或链接",true,v->{});
    AlertDialog dialog=new AlertDialog.Builder(a).setTitle("抖音链接提取").setView(body)
        .setNegativeButton("取消",null).setPositiveButton("提取",null).create();
    dialog.setOnShowListener(v->dialog.getButton(-1).setOnClickListener(b->{
      String share=input.getText().toString();
      if(!UiRules.hasDouyinUrl(share)){input.setError("请粘贴有效的抖音分享链接");return;}
      dialog.dismiss();
      a.launchGateway(()->a.app.extractDouyinVideo(share,(job,error)->{
        if(error!=null){a.toast(error);return;}
        if(job!=null)for(File f:job.files)if(job.artifactKind(f).equals("video")){
          relay(f,task,slot);return;
        }
        a.toast("未找到视频产物");
      }));
    }));
    UiKit.showModal(dialog);
  }
  void record(Consumer<File> callback) {
    mic(()->{
      if(a.isDestroyed()||a.isFinishing())return;
      LinearLayout body=a.vertical();a.pad(body,20);
      TextView timer=a.text("00:00 / 02:00",16,INK,true);body.addView(timer);
      ProgressBar level=new ProgressBar(a,null,android.R.attr.progressBarStyleHorizontal);level.setMax(32768);body.addView(level);
      recorder=new AudioRecorder(a);preview=new MediaPlayerViews(a);
      UiKit ui=new UiKit(a);
      AlertDialog d=new AlertDialog.Builder(a).setTitle("应用内录音").setView(body)
          .setNegativeButton("取消",null).create();
      recording=d;
      final File[] file={null};
      TextView action=a.pill("开始录音",false,()->{});
      LinearLayout container=a.vertical();container.setTag("recordPreview");
      action.setOnClickListener(view->{
        if(recorder.isRecording()){recorder.stop();action.setEnabled(false);action.setText("正在结束录音…");return;}
        preview.close();
        container.removeAllViews();
        if(file[0]!=null){file[0].delete();file[0]=null;}
        try{
          if(a.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)return;
          recorder.start(new AudioRecorder.Listener(){
            public void progress(double seconds,int amp){
              a.runOnUiThread(()->{if(d.isShowing()){timer.setText(UiKit.time((long)(seconds*1000))+" / 02:00");level.setProgress(amp);}});
            }
            public void finished(File wav,String error){
              a.runOnUiThread(()->{
                if(!d.isShowing()){if(wav!=null)wav.delete();return;}
                action.setEnabled(true);action.setText("重新录音");
                if(error!=null){a.toast(error);return;}
                file[0]=wav;
                LinearLayout current=(LinearLayout)body.findViewWithTag("recordPreview");
                current.removeAllViews();
                if(wav!=null){
                  preview.audio(current,wav);
                  ui.button(current,"使用此录音",()->{file[0]=null;d.dismiss();callback.accept(wav);});
                }
              });
            }
          });
          action.setText("停止录音");
        }catch(Exception e){a.toast("无法开始录音");}
      });
      body.addView(action);body.addView(container);
      d.setOnDismissListener(x->{recorder.cancel();preview.close();if(file[0]!=null)file[0].delete();recording=null;});
      UiKit.showModal(d);
    });
  }
  void stop() { if(recording!=null)recording.dismiss(); }
  void export(File file,String type) {
    exporting=file;
    if(type.startsWith("audio/"))audioExport.launch(file.getName());else videoExport.launch(file.getName());
  }
  void save(Uri uri) {
    File file=exporting;if(uri==null||file==null)return;
    a.app.io.execute(()->{
      try(InputStream in=new FileInputStream(file);OutputStream out=a.getContentResolver().openOutputStream(uri)){
        if(out==null)throw new IOException();
        byte[] buffer=new byte[8192];int count;
        while((count=in.read(buffer))!=-1)out.write(buffer,0,count);
        a.runOnUiThread(()->a.toast("文件已保存"));
      }catch(Exception e){a.runOnUiThread(()->a.toast("文件保存失败"));}
    });
  }
}
