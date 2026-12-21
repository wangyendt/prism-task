package com.wayne.prismtask;

import static com.wayne.prismtask.Visuals.*;
import android.app.AlertDialog;
import android.widget.*;
import java.io.File;
import java.util.function.Consumer;

/** Nonblocking trim/export; the source remains untouched until a new MP4 is finalized. */
final class VideoTrimDialog {
  static String description(MediaProcessor.VideoMeta m) {
    return m.width()+"×"+m.height()+" · "+UiKit.time(m.durationMs())+" · "+UiKit.bytes(m.sizeBytes());
  }
  static void open(MainActivity a, File source, boolean studio, Consumer<File> callback) {
    a.app.io.execute(() -> {
      try {
        var meta=MediaProcessor.probeVideo(a,source);
        var image=MediaProcessor.videoThumbnail(source,720);
        a.runOnUiThread(() -> {
          if(a.isDestroyed() || a.isFinishing()) return;
          LinearLayout body=a.vertical(); a.pad(body,20);
          ImageView preview=new ImageView(a); preview.setImageBitmap(image);
          preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
          body.addView(preview,new LinearLayout.LayoutParams(-1,a.dp(160)));
          a.hint(body,description(meta),MUTED);
          CheckBox limit=new UiKit(a).check(body,"高级视频工坊 · ≤20 秒",studio,v -> {});
          limit.setEnabled(!studio);
          int max=(int)Math.min(Integer.MAX_VALUE,Math.max(1,(meta.durationMs()+99)/100));
          SeekBar start=new SeekBar(a), end=new SeekBar(a);
          start.setMinimumHeight(a.dp(48));end.setMinimumHeight(a.dp(48));
          start.setMax(max); end.setMax(max); end.setProgress((int)Math.min(max,studio?200:max));
          TextView label=a.text("",14,INK,true); body.addView(label);
          body.addView(a.text("开始",12,MUTED,false)); body.addView(start);
          body.addView(a.text("结束",12,MUTED,false)); body.addView(end);
          Runnable update=() -> {
            UiRules.Trim t=UiRules.trim(meta.durationMs(),start.getProgress()*100L,end.getProgress()*100L,limit.isChecked());
            label.setText(String.format(java.util.Locale.ROOT,"%.1f – %.1f 秒",t.start()/1000d,t.end()/1000d));
          };
          SeekBar.OnSeekBarChangeListener listener=new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar bar){}
            public void onStopTrackingTouch(SeekBar bar){}
            public void onProgressChanged(SeekBar bar,int p,boolean user){update.run();}
          };
          start.setOnSeekBarChangeListener(listener); end.setOnSeekBarChangeListener(listener);
          limit.setOnCheckedChangeListener((v,b)->update.run()); update.run();
          a.hint(body,"普通视频 ≤250 帧；导出 MP4，保留音轨。",MUTED);
          ProgressBar progress=new ProgressBar(a); progress.setVisibility(android.view.View.GONE); body.addView(progress);
          ScrollView scroll=new ScrollView(a); scroll.addView(body);
          AlertDialog dialog=new AlertDialog.Builder(a).setTitle("截取视频").setView(scroll)
              .setNegativeButton("取消",null).setPositiveButton("导出片段",null).create();
          dialog.setOnShowListener(v -> dialog.getButton(-1).setOnClickListener(button -> {
            boolean preset=limit.isChecked();
            UiRules.Trim t=UiRules.trim(meta.durationMs(),start.getProgress()*100L,end.getProgress()*100L,preset);
            dialog.getButton(-1).setEnabled(false); dialog.getButton(-2).setEnabled(false);
            dialog.setCancelable(false); progress.setVisibility(android.view.View.VISIBLE);
            a.app.io.execute(() -> {
              File dst=null;
              try {
                dst=File.createTempFile("trim-",".mp4",a.getCacheDir());
                MediaProcessor.prepareVideo(a,source,t.start(),t.end(),preset?2073600:1250000,
                    preset?600:250,32L*1048576,dst);
                File result=dst;
                a.runOnUiThread(() -> { dialog.dismiss(); if(!a.isDestroyed()) callback.accept(result); else result.delete(); });
              } catch(Exception e) {
                if(dst!=null) dst.delete();
                a.runOnUiThread(() -> { dialog.dismiss(); a.toast("视频导出失败，请缩短片段后重试"); });
              }
            });
          }));
          dialog.show();
        });
      } catch(Exception e) { a.runOnUiThread(() -> a.toast("无法读取视频")); }
    });
  }
}
