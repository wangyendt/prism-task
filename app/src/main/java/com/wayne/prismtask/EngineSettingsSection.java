package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.app.AlertDialog;
import android.view.View;
import android.widget.*;

/** Connection forms are independent; asynchronous updates never erase unsaved credentials. */
final class EngineSettingsSection {
  final MainActivity a;
  final UiKit ui;
  TextView mediaStatus,llmStatus,asrStatus,storage;
  ProgressBar progress;
  View download,cancel,delete;
  EngineSettingsSection(MainActivity a){this.a=a;ui=new UiKit(a);}
  void render() {
    PrismApp app=a.app;
    a.gap(a.content,16);
    LinearLayout media=a.card(a.content);
    a.eyebrow(media,"MEDIA / 媒体工坊");
    EditText base=a.field(app.mediaBase,"媒体服务地址",false);media.addView(base);
    a.gap(media,8);
    EditText token=a.field("",app.hasToken("media")?"普通密钥已保存":"普通 Token",true);media.addView(token);
    a.gap(media,8);
    LinearLayout advanced=a.vertical();advanced.setVisibility(View.GONE);
    ui.button(media,"高级视频工坊密钥 ▾",()->advanced.setVisibility(advanced.getVisibility()==View.VISIBLE?View.GONE:View.VISIBLE));
    EditText studio=a.field("",app.hasToken("studio")?"专用密钥已保存":"Studio Token",true);advanced.addView(studio);media.addView(advanced);
    a.gap(media,8);
    a.hint(media,"同一地址留空保留凭证；切换地址需重新输入（未使用可留空）。",MUTED);
    a.gap(media,8);
    ui.button(media,"保存并刷新目录",()->{
      String endpoint=base.getText().toString(), normal=token.getText().toString().trim(), special=studio.getText().toString().trim();
      boolean same;
      try{same=Protocol.base(endpoint).equals(app.mediaBase);}catch(Exception e){same=false;}
      app.configureMedia(endpoint,same&&normal.isEmpty()?null:normal,same&&special.isEmpty()?null:special);
    });
    mediaStatus=a.text("",12,MUTED,false);media.addView(mediaStatus);
    ui.button(media,"刷新媒体目录",()->app.refreshMediaCatalog(true));

    a.gap(a.content,16);
    LinearLayout llm=a.card(a.content);a.eyebrow(llm,"LOCAL / 本地模型");
    LinearLayout independent=a.vertical();
    CheckBox reuse=ui.check(llm,"复用媒体工坊地址与密钥",app.llmBase.isEmpty(),v->independent.setVisibility(v?View.GONE:View.VISIBLE));
    EditText llmBase=a.field(app.llmBase.isEmpty()?app.mediaBase:app.llmBase,"独立服务地址",false);independent.addView(llmBase);
    a.gap(independent,8);
    EditText llmToken=a.field("",!app.llmBase.isEmpty()&&app.hasToken("llm")?"密钥已保存 / 输入替换":"独立 Token",true);independent.addView(llmToken);
    independent.setVisibility(reuse.isChecked()?View.GONE:View.VISIBLE);llm.addView(independent);
    ui.button(llm,"保存并刷新模型状态",()->{
      String t=llmToken.getText().toString().trim();
      app.configureLlm(llmBase.getText().toString(),t.isEmpty()?null:t,reuse.isChecked());
    });
    llmStatus=a.text("",12,MUTED,false);llm.addView(llmStatus);
    ui.button(llm,"刷新本地模型状态",()->app.refreshLlmModels(true));

    a.gap(a.content,16);
    LinearLayout asr=a.card(a.content);a.eyebrow(asr,"ASR / 离线语音识别");
    asr.addView(a.text("SenseVoice-Small",18,INK,true));a.gap(asr,8);
    asrStatus=a.text("",12,MUTED,false);asr.addView(asrStatus);
    progress=new ProgressBar(a,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(100);asr.addView(progress);
    download=a.button("下载模型（约 240 MB）","download",false,app::downloadAsrModel);asr.addView(download);
    cancel=a.button("取消下载","close",false,app.localAsr::cancelDownload);asr.addView(cancel);
    delete=a.button("删除离线模型","close",false,()->UiKit.showModal(new AlertDialog.Builder(a).setTitle("删除离线模型？")
        .setNegativeButton("取消",null).setPositiveButton("删除",(d,w)->app.deleteAsrModel())));asr.addView(delete);
    ui.check(asr,"允许远程 ASR 回退（上传音频）",app.prefs.getBoolean("remoteAsr",false),v->{
      app.prefs.edit().putBoolean("remoteAsr",v).apply();app.localAsr.setRemoteAllowed(v);
    });
    a.gap(a.content,16);
    LinearLayout policy=a.card(a.content);a.eyebrow(policy,"STORAGE / 作品存储与保留策略");
    ui.chips(policy,new String[]{"all","recent"},new String[]{"保留全部作品","保留最近 30 条"},app.keepAllJobs?"all":"recent",
        v->{app.setKeepAllJobs(v.equals("all"));a.renderPreservingScroll();});
    a.gap(policy,10);
    storage=a.text("计算存储占用…",12,MUTED,false);policy.addView(storage);
    a.hint(policy,"仅在本机保存与跟踪；清除不会删除服务端任务。",MUTED);
    ui.button(policy,"清除历史记录",()->UiKit.showModal(new AlertDialog.Builder(a).setTitle("清除全部本机记录与已下载产物？")
        .setNegativeButton("保留",null).setPositiveButton("清除",(d,w)->app.clearHistory())));
    update();
  }
  void update(){
    PrismApp app=a.app;
    if(mediaStatus==null)return;
    mediaStatus.setText(app.visibleMediaRefresh()?"正在刷新目录…":app.mediaCatalog==null?"尚无目录":
        "目录已缓存 · "+app.mediaCatalog.tasks().values().stream().filter(t->t.optBoolean("enabled",true)).count()
            +" / "+app.mediaCatalog.tasks().size()+" 项可用 · 视频提取"+(app.mediaCatalog.extractorReady()?"已就绪":"未就绪"));
    llmStatus.setText(app.refreshingLlm?"正在刷新…":app.llmCatalog==null?"尚无模型状态":
        "已就绪 "+app.llmCatalog.models().stream().filter(m->m.ready()&&m.runnable()).count()+" / "+app.llmCatalog.models().size());
    boolean available=app.localAsr.nativeAvailable(),ready=app.localAsr.isModelDownloaded(),busy=app.asrWorking||app.localAsr.isDownloading();
    asrStatus.setText((available?"离线组件可用":"离线组件不可用")+" · "+(ready?"模型已下载":busy?"正在处理":"模型未下载"));
    progress.setProgress(app.asrProgress);download.setEnabled(available&&!ready&&!busy);cancel.setEnabled(busy);
    delete.setEnabled(ready&&!busy);
    if (!busy || storage.getText().toString().startsWith("计算")) {
      TextView label=storage;
      app.io.execute(()->{long bytes=app.storageUsedBytes();a.runOnUiThread(()->label.setText("本机存储 · "+UiKit.bytes(bytes)));});
    }
  }
}
