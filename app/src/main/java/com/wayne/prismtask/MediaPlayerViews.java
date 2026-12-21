package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.widget.*;
import java.io.File;
import java.util.*;

/** Playback is opt-in. All native players and periodic updates are scoped to the current render. */
final class MediaPlayerViews {
  final MainActivity a;
  final UiKit ui;
  final Handler handler=new Handler(Looper.getMainLooper());
  final List<Runnable> release=new ArrayList<>();
  private MediaPlayer voicePlayer;
  private TextView voiceButton;
  private boolean voiceReady;
  MediaPlayerViews(MainActivity a) { this.a=a; ui=new UiKit(a); }
  void close() {
    stopVoice();
    handler.removeCallbacksAndMessages(null);
    for(Runnable r:release) r.run();
    release.clear();
  }
  private void stopVoice() {
    MediaPlayer previous=voicePlayer; voicePlayer=null; voiceReady=false;
    if(previous!=null)previous.release();
    if(voiceButton!=null){voiceButton.setText("试听");voiceButton=null;}
  }
  /** Voice library cards allocate no decoders until playback is explicitly requested. */
  void compactAudio(LinearLayout parent,File file) {
    TextView play=a.pill("试听",false,()->{});
    play.setOnClickListener(view->{
      if(voiceButton==play && voicePlayer!=null){
        if(!voiceReady){stopVoice();return;}
        try{
          if(voicePlayer.isPlaying()){voicePlayer.pause();play.setText("继续试听");}
          else {voicePlayer.start();play.setText("暂停");}
        }catch(RuntimeException e){stopVoice();a.toast("无法播放音频");}
        return;
      }
      stopVoice();
      try {
        MediaPlayer player=new MediaPlayer();voicePlayer=player;voiceButton=play;
        play.setText("正在加载…");player.setDataSource(file.getAbsolutePath());
        player.setOnPreparedListener(mp->{if(voicePlayer==mp){voiceReady=true;mp.start();play.setText("暂停");}});
        player.setOnCompletionListener(mp->{if(voicePlayer==mp)stopVoice();});
        player.setOnErrorListener((mp,what,extra)->{if(voicePlayer==mp){stopVoice();a.toast("无法播放音频");}return true;});
        player.prepareAsync();
      }catch(Exception e){stopVoice();a.toast("无法播放音频");}
    });
    parent.addView(play);
  }
  void audio(LinearLayout parent,File file) {
    TextView time=a.text("00:00 / --:--",12,MUTED,false);
    SeekBar seek=new SeekBar(a);
    seek.setMinimumHeight(a.dp(48));
    seek.setEnabled(false);
    final MediaPlayer[] holder={null};
    final boolean[] ready={false};
    TextView play=a.pill("播放",false,()-> {
      try {
        MediaPlayer p=holder[0];
        if(p==null) return;
        if(!ready[0]) return;
        if(p.isPlaying()) p.pause(); else p.start();
      } catch(RuntimeException e) { a.toast("音频播放失败"); }
    });
    parent.addView(play); parent.addView(seek); parent.addView(time);
    try {
      MediaPlayer p=new MediaPlayer(); holder[0]=p;
      release.add(()->{ holder[0]=null; p.release(); });
      p.setDataSource(file.getAbsolutePath());
      p.setOnPreparedListener(mp -> { ready[0]=true; seek.setEnabled(true); seek.setMax(mp.getDuration()); });
      p.setOnErrorListener((mp,what,extra)->{ a.toast("无法播放音频"); ready[0]=false; return true; });
      p.prepareAsync();
      seek.setOnSeekBarChangeListener(seeker(pos->{if(ready[0] && holder[0]!=null) p.seekTo(pos);}));
      handler.post(new Runnable(){
        public void run(){
          if(holder[0]==null) return;
          if(ready[0]) try {
            seek.setProgress(p.getCurrentPosition());
            time.setText(UiKit.time(p.getCurrentPosition())+" / "+UiKit.time(p.getDuration()));
            play.setText(p.isPlaying()?"暂停":"播放");
          } catch(RuntimeException ignored){}
          handler.postDelayed(this,300);
        }
      });
    } catch(Exception e) { a.hint(parent,"无法读取音频，仍可保存文件。",CORAL); }
  }
  void video(LinearLayout parent,File file,PrismApp.Job job) {
    VideoView video=new VideoView(a);
    parent.addView(video,new LinearLayout.LayoutParams(-1,a.dp(220)));
    TextView meta=a.text(job.upscaled?"已超清 · "+UiKit.safe(job.upscaleModel):"视频产物",12,MINT,true);
    parent.addView(meta);
    TextView time=a.text("00:00 / --:--",12,MUTED,false);
    SeekBar seek=new SeekBar(a); seek.setEnabled(false);
    seek.setMinimumHeight(a.dp(48));
    final MediaPlayer[] player={null};
    final boolean[] closed={false};
    TextView play=a.pill("播放",false,()-> {
      if(video.isPlaying()) video.pause(); else video.start();
    });
    parent.addView(play); parent.addView(seek); parent.addView(time);
    CheckBox loop=ui.check(parent,"循环播放",false,b->{ if(player[0]!=null) player[0].setLooping(b); });
    video.setOnPreparedListener(p->{
      if(closed[0]) return;
      player[0]=p; p.setLooping(loop.isChecked());
      seek.setEnabled(true); seek.setMax(video.getDuration());
      meta.setText(p.getVideoWidth()+"×"+p.getVideoHeight()+" · "+UiKit.time(p.getDuration())+
          (job.upscaled?" · 已超清 "+UiKit.safe(job.upscaleModel):""));
      video.seekTo(1);
    });
    video.setOnErrorListener((p,w,e)->{a.toast("无法播放视频，可保存后查看");return true;});
    video.setVideoPath(file.getAbsolutePath());
    seek.setOnSeekBarChangeListener(seeker(pos->{if(!closed[0] && player[0]!=null) video.seekTo(pos);}));
    release.add(()->{closed[0]=true;player[0]=null;video.stopPlayback();});
    handler.post(new Runnable(){
      public void run(){
        if(closed[0]) return;
        if(player[0]!=null) {
          seek.setProgress(video.getCurrentPosition());
          time.setText(UiKit.time(video.getCurrentPosition())+" / "+UiKit.time(video.getDuration()));
          play.setText(video.isPlaying()?"暂停":"播放");
        }
        handler.postDelayed(this,300);
      }
    });
  }
  static SeekBar.OnSeekBarChangeListener seeker(java.util.function.IntConsumer callback) {
    return new SeekBar.OnSeekBarChangeListener(){
      public void onStartTrackingTouch(SeekBar b){}
      public void onStopTrackingTouch(SeekBar b){}
      public void onProgressChanged(SeekBar b,int p,boolean user){if(user)callback.accept(p);}
    };
  }
  void result(LinearLayout parent,PrismApp.Job job,File file) {
    String kind=job.artifactKind(file);
    LinearLayout card=a.card(parent);
    a.eyebrow(card,kind.equals("video")?"OUTPUT / 视频产物":"OUTPUT / 音频产物");
    if(kind.equals("video")) video(card,file,job); else audio(card,file);
    a.gap(card,12);
    ui.button(card,"保存",()->a.inputsUi.export(file,job.artifactMime(file)));
    a.gap(card,8);
    ui.button(card,"分享",()->a.shareFile(file,job.artifactMime(file)));
    if(kind.equals("video")) relay(card,file,true);
    a.gap(parent,16);
  }
  void relay(LinearLayout parent,File file,boolean video) {
    a.gap(parent,10);
    String[] ids=video?new String[]{"video_upscale","extend_video","video.studio"}:
        new String[]{"image_upscale","image_to_video","image_to_image"};
    String[] labels=video?new String[]{"送去超清","继续续写","送去换脸"}:
        new String[]{"送去超清","转图生视频","转图生图"};
    ui.chips(parent,ids,labels,"",id->a.inputsUi.relay(file,id,video?"video":"image"));
  }
}
