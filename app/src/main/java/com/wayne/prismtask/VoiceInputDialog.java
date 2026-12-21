package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.Manifest;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.speech.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;

/** Prompt dictation: local recording, system recognition, or explicitly requested cloud ASR. */
final class VoiceInputDialog {
  final MainActivity a;
  final ActivityResultLauncher<Intent> system;
  final ActivityResultLauncher<String[]> recordingPicker;
  SpeechRecognizer recognition;
  AlertDialog dialog;
  EditText target;
  String targetEngine="codex",targetTask="";
  int caretStart=-1,caretEnd=-1;
  record Destination(EditText input,String engine,String task,int start,int end,WorkflowDrafts.Dictation dictation) {}
  VoiceInputDialog(MainActivity a) {
    this.a=a;
    system=a.registerForActivityResult(new ActivityResultContracts.StartActivityForResult(),result->{
      if(result.getResultCode()==android.app.Activity.RESULT_OK && result.getData()!=null)
        insert(result.getData().getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS));
    });
    recordingPicker=a.registerForActivityResult(new ActivityResultContracts.OpenDocument(),uri->{
      if(uri!=null)remoteImport(uri);
    });
  }
  void open(EditText input) {
    open(input, null);
  }
  void open(EditText input, WorkflowDrafts.Dictation dictation) {
    target=input;
    targetEngine=dictation == null ? a.app.engine : "workflow";
    a.app.workflows.dictation = dictation;
    targetTask=a.app.mediaDraft.task;
    caretStart=input.getSelectionStart();
    caretEnd=input.getSelectionEnd();
    LinearLayout body=a.vertical();a.pad(body,20);
    UiKit ui=new UiKit(a);
    a.eyebrow(body,"离线 SOTA 识别 / SenseVoice-Small");
    TextView status=a.text("",13,MUTED,false);body.addView(status);
    ProgressBar progress=new ProgressBar(a,null,android.R.attr.progressBarStyleHorizontal);
    progress.setMax(100);body.addView(progress);
    TextView local=a.pill("",false,()->{
      if(!a.app.localAsr.nativeAvailable()){a.toast("此版本未安装离线识别组件");return;}
      if(!a.app.localAsr.isModelDownloaded()){a.app.downloadAsrModel();return;}
      dialog.dismiss();a.inputsUi.record(wav->transcribe(wav,false));
    });
    body.addView(local);a.gap(body,12);
    ui.button(body,"Android 系统语音输入",()->{dialog.dismiss();a.inputsUi.mic(this::systemRecognize);});
    a.gap(body,12);
    a.eyebrow(body,"云端语音识别 / Paraformer");
    a.hint(body,"仅在明确选择时上传录音到媒体服务。",CORAL);
    ui.button(body,"录音并使用云端识别",()->{
      dialog.dismiss();confirmRemote(()->a.inputsUi.record(wav->transcribe(wav,true)));
    });
    ui.button(body,"导入音频并使用云端识别",()->{
      dialog.dismiss();confirmRemote(()->recordingPicker.launch(new String[]{"audio/*"}));
    });
    Runnable update=()->{
      boolean available=a.app.localAsr.nativeAvailable(), downloaded=a.app.localAsr.isModelDownloaded();
      status.setText(!available?"离线组件不可用，可使用系统语音":downloaded?"已就绪 · 无需网络":"需要下载约 240 MB 模型");
      local.setText(downloaded?"录音并离线识别":a.app.localAsr.isDownloading()?"正在下载…":"下载离线模型");
      local.setEnabled(available&&!a.app.asrWorking&&!a.app.localAsr.isDownloading());
      progress.setProgress(a.app.asrProgress);
    };
    PrismApp.Listener listener=event->{if(event.equals("asr"))update.run();};
    a.app.listeners.add(listener);
    dialog=new AlertDialog.Builder(a).setTitle("语音转文字").setView(body).setNegativeButton("关闭",null).create();
    dialog.setOnDismissListener(v->a.app.listeners.remove(listener));
    UiKit.showModal(dialog);update.run();
  }
  void restore(Bundle b){
    if(b==null)return;
    targetEngine=b.getString("voiceEngine","codex");targetTask=b.getString("voiceTask","");
    caretStart=b.getInt("voiceStart",-1);caretEnd=b.getInt("voiceEnd",-1);
  }
  void state(Bundle b){
    b.putString("voiceEngine",targetEngine);b.putString("voiceTask",targetTask);
    b.putInt("voiceStart",caretStart);b.putInt("voiceEnd",caretEnd);
  }
  Destination destination(){return new Destination(target,targetEngine,targetTask,caretStart,caretEnd,
      "workflow".equals(targetEngine) ? a.app.workflows.dictation : null);}
  void confirmRemote(Runnable start) {
    UiKit.showModal(new AlertDialog.Builder(a).setTitle("使用云端识别？").setMessage("音频将发送到配置的媒体服务。")
        .setNegativeButton("取消",null).setPositiveButton("同意并继续",(d,w)->start.run()));
  }
  void transcribe(File wav,boolean remote) {
    Destination destination=destination();
    a.toast("正在识别语音…");
    a.app.io.execute(()->{
      try {
        String text=remote?a.app.localAsr.transcribeRemote(wav,"audio/wav"):a.app.localAsr.transcribeWav(wav);
        a.runOnUiThread(()->insert(destination,text));
      }catch(Exception e){a.runOnUiThread(()->a.toast("语音识别失败，请检查模型、录音或连接"));}
      finally{wav.delete();}
    });
  }
  void remoteImport(Uri uri) {
    Destination destination=destination();
    a.toast("正在识别导入音频…");
    a.app.io.execute(()->{
      File temp=null;
      try {
        temp=File.createTempFile("voice-import-",".tmp",a.getCacheDir());
        String mime=MediaProcessor.normalizeMime(a.getContentResolver().getType(uri),uri.getLastPathSegment());
        MediaProcessor.copyUriBounded(a,uri,temp,48L*1048576);
        String text=a.app.localAsr.transcribeRemote(temp,mime);
        a.runOnUiThread(()->insert(destination,text));
      }catch(Exception e){a.runOnUiThread(()->a.toast("音频识别失败，请检查格式和连接"));}
      finally{if(temp!=null)temp.delete();}
    });
  }
  void insert(List<String> values) {
    if(values!=null&&!values.isEmpty())insert(destination(),values.get(0));
  }
  void insert(Destination destination,String text) {
    if(text==null||text.isBlank())return;
    EditText input=destination.input();
    if (input!=null && input.isAttachedToWindow() && !a.isDestroyed()) {
      int start=input.getSelectionStart(),end=input.getSelectionEnd();
      if(start<0||end<0)start=end=input.length();
      input.getText().replace(Math.min(start,end),Math.max(start,end),text);
    } else {
      if ("workflow".equals(destination.engine())) {
        WorkflowDrafts.Dictation target = destination.dictation();
        String existing = target == null ? null : target.read().get();
        if (existing == null) { a.toast("原工作流输入已移除，请重新识别"); return; }
        int start = destination.start(), end = destination.end();
        String updated = input != null && existing.contentEquals(input.getText()) &&
            start >= 0 && end >= 0 && start <= existing.length() && end <= existing.length()
            ? existing.substring(0, Math.min(start,end)) + text + existing.substring(Math.max(start,end))
            : existing + (existing.isEmpty() ? "" : " ") + text;
        target.write().accept(updated);
        a.app.emit("workflow");
        return;
      }
      String existing=switch(destination.engine()){
        case "llm" -> a.app.llmDraft.prompt;
        case "media" -> a.app.mediaDraft.draft(destination.task()).prompt;
        default -> a.app.prompt;
      };
      // If the user edited the draft meanwhile, append rather than replacing an unknown selection.
      String updated=existing;
      int start=destination.start(),end=destination.end();
      if(input!=null&&existing.contentEquals(input.getText())&&start>=0&&end>=0&&start<=existing.length()&&end<=existing.length())
        updated=existing.substring(0,Math.min(start,end))+text+existing.substring(Math.max(start,end));
      else updated=existing+(existing.isEmpty()?"":" ")+text;
      switch(destination.engine()){
        case "llm" -> a.app.llmDraft.prompt=updated;
        case "media" -> a.app.mediaDraft.draft(destination.task()).prompt=updated;
        default -> a.app.prompt=updated;
      }
      a.app.emit("draft");
    }
  }
  void systemRecognize() {
    if(a.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)return;
    try {
      recognition=a.app.localAsr.startSystemRecognition("zh-CN",new RecognitionListener(){
        public void onReadyForSpeech(Bundle b){}
        public void onBeginningOfSpeech(){}
        public void onRmsChanged(float f){}
        public void onBufferReceived(byte[] b){}
        public void onEndOfSpeech(){}
        public void onError(int error){release();a.toast("系统识别未完成，请重试");}
        public void onResults(Bundle b){insert(b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION));release();}
        public void onPartialResults(Bundle b){}
        public void onEvent(int i,Bundle b){}
      });
      a.toast("请开始说话…");
    }catch(RuntimeException e){
      try{system.launch(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
          .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
          .putExtra(RecognizerIntent.EXTRA_LANGUAGE,"zh-CN")
          .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,true));}
      catch(RuntimeException ignored){a.toast("设备没有可用的系统语音识别应用");}
    }
  }
  void release(){if(recognition!=null){recognition.destroy();recognition=null;}}
  void close(){release();if(dialog!=null&&dialog.isShowing())dialog.dismiss();}
}
