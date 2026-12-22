package com.wayne.prismtask;

import static org.junit.Assert.*;
import org.junit.Test;
import org.json.JSONObject;
import org.json.JSONArray;

public class UiRulesTest {
  @Test public void granularJobProgressAlwaysIncludesTotalElapsedTime() throws Exception {
    JSONObject p = new JSONObject().put("label", "2× SPAN 超清").put("current", 640)
        .put("total", 1331).put("unit", "frames").put("secondsDone", 26.7)
        .put("secondsTotal", 55.5).put("percent", 48.1).put("gpus", new JSONArray("[1,2,3]"));
    String summary = "2× SPAN 超清 · 26.7s / 55.5s（640 / 1331 帧）· 48% · 并行 3 卡";
    assertEquals(summary + " · 已用时 59 秒", UiRules.jobProgressText("upscaling", "超清增强中", "", 1000, 0, 60000, p));
    assertEquals(summary + " · 已用时 1 分 0 秒", UiRules.jobProgressText("upscaling", "超清增强中", "", 1000, 0, 61000, p));
    assertEquals("排队中 · 第 2 位 · 已用时 1 分 3 秒", UiRules.jobProgressText("queued", "排队中", "", 1000, 0, 64000,
        new JSONObject().put("queuePosition", 2)));
    assertEquals("处理中 · 正在处理 · 已用时 1 分 3 秒", UiRules.jobProgressText("running", "处理中", "正在处理", 1000, 0, 64000, null));
    assertEquals("已完成 · 用时 1 分 4 秒", UiRules.jobProgressText("completed", "已完成", "", 1000, 65000, 99000, p));
    assertEquals(summary, UiRules.jobProgressText("upscaling", "超清增强中", "", 0, 0, 64000, p));
  }

  @Test public void realProgressHasPriorityExceptTransfersAndTerminal() throws Exception {
    JSONObject progress = new JSONObject().put("percent", 48.1).put("current", 6).put("total", 8);
    assertEquals(48.1, UiRules.statusProgress("upscaling", 999999, 0, 0, progress), 0);
    assertEquals(37, UiRules.statusProgress("uploading", 0, 37, 100, progress), 0);
    assertEquals(43, UiRules.statusProgress("downloading", 0, 43, 100, progress), 0);
    assertEquals(100, UiRules.statusProgress("completed", 0, 0, 0, progress), 0);
    progress.remove("percent");
    assertEquals(75, UiRules.statusProgress("running", 0, 0, 0, progress), 0);
    progress.put("percent", 200).put("current", 10);
    assertEquals(100, UiRules.statusProgress("running", 0, 0, 0, progress), 0);
    progress.put("total", 0).put("percent", "50");
    assertEquals(UiRules.statusProgress("running", 90000), UiRules.statusProgress("running", 90000, 0, 0, progress), 0);
    assertEquals(0, UiRules.statusProgress("queued", 0, 0, 0, new JSONObject().put("percent", 0)), 0);
  }

  @Test public void richProgressDetailMatchesDesktopForAllUnits() throws Exception {
    JSONObject p = new JSONObject().put("label", "2× SPAN 超清").put("phase", "upscaling")
        .put("percent", 48.1).put("current", 640).put("total", 1331).put("unit", "frames")
        .put("secondsDone", 26.7).put("secondsTotal", 55.5).put("gpus", new JSONArray("[1,2,3,4,5,6,7]"));
    assertEquals("2× SPAN 超清 · 26.7s / 55.5s（640 / 1331 帧）· 48% · 并行 7 卡", UiRules.progressDetail(p));
    p.put("step", 5).put("steps", 8);
    assertEquals("2× SPAN 超清 · 26.7s / 55.5s（640 / 1331 帧）· 步数 5/8 · 48% · 并行 7 卡", UiRules.progressDetail(p));
    String[][] fixtures = {{"images","张"},{"items","项"},{"chunks","段"},{"segments","段"},{"shots","镜"},{"steps","步"}};
    for (String[] fixture : fixtures) {
      JSONObject count = new JSONObject().put("label", "提升画质").put("unit", fixture[0]).put("current", 2).put("total", 4)
          .put("gpus", new JSONArray("[1]"));
      if (fixture[0].equals("steps")) count.put("step", 2).put("steps", 4);
      assertEquals("提升画质 · 2 / 4 " + fixture[1] + " · 50%", UiRules.progressDetail(count));
    }
    assertEquals("排队中 · 第 2 位", UiRules.progressDetail(new JSONObject().put("phase", "queued").put("queuePosition", 2)));
    assertEquals("正在采样 · 6 / 8 步 · 75%", UiRules.progressDetail(new JSONObject().put("label", "正在采样")
        .put("unit", "steps").put("current", 6).put("total", 8).put("percent", 75)));
    assertEquals("2.1s / 3.3s", UiRules.progressDetail(new JSONObject().put("secondsDone", 2.15).put("secondsTotal", 3.25)));
    assertEquals("", UiRules.progressDetail(null));
    assertEquals("", UiRules.progressDetail(new JSONObject().put("current", 3).put("total", 0)));
  }

  @Test public void semanticStatusPaletteAndProgress() {
    String[] statuses = {"submitting","queued","running","upscaling","completed","failed","cancelled","needs_input"};
    int[] colors = {0xff64d8e8,0xfff2c97d,0xff5ec8f2,0xffa8b4ff,0xff5ce0b8,0xfff28b82,0xff7e95a3,0xfff2b872};
    int[] initial = {12,22,30,86,100,100,100,70};
    for (int i = 0; i < statuses.length; i++) {
      assertEquals(colors[i], UiRules.statusColor(statuses[i]));
      assertEquals(initial[i], UiRules.statusProgress(statuses[i], 0), 0.001);
      assertEquals(initial[i], UiRules.statusProgress(statuses[i], -1), 0.001);
      double progress = UiRules.statusProgress(statuses[i], 90000);
      assertTrue(progress >= initial[i] && progress <= 100);
    }
    assertTrue(UiRules.statusProgress("running",90000)>30 && UiRules.statusProgress("running",90000)<84);
    assertTrue(UiRules.statusProgress("upscaling",45000)>86 && UiRules.statusProgress("upscaling",45000)<96);
  }

  @Test public void transferProgressUsesBytesNotElapsedTime() {
    assertEquals(0xff38bdf8, UiRules.statusColor("uploading"));
    assertEquals(0xff34d399, UiRules.statusColor("downloading"));
    assertEquals(37, UiRules.statusProgress("uploading",90000,37,100),0.001);
    assertEquals(43, UiRules.statusProgress("downloading",0,43,100),0.001);
    assertEquals(0, UiRules.statusProgress("downloading",0,10,0),0.001);
    assertEquals(100, UiRules.statusProgress("uploading",0,101,100),0.001);
    assertEquals(22, UiRules.statusProgress("queued",0,0,0),0.001);
    assertEquals(100, UiRules.statusProgress("completed",0,0,0),0.001);
    assertEquals("上传中 · 5.2 / 14.1 MiB · 37%", UiRules.transferText("uploading", (long)(5.2*1048576), (long)(14.1*1048576)));
    assertEquals("下载作品 · 4.8 / 11.2 MiB · 43%", UiRules.transferText("downloading", (long)(4.8*1048576), (long)(11.2*1048576)));
  }

  @Test public void ordinaryVideoTrimRetains250FrameDuration() {
    long max = MediaProtocol.videoLimits(null,null).durationMs();
    assertEquals(new UiRules.Trim(0,10417), UiRules.trim(40000,0,40000,max));
  }
  private boolean tap(float x, float y, float endX, float endY) {
    return UiRules.isBackdropTap(x, y, endX, endY, 10, 20, 90, 80, 5);
  }

  @Test public void acceptsAllSidesAndExactSlop() {
    assertTrue(tap(1, 40, 4, 44));
    assertTrue(tap(91, 40, 92, 41));
    assertTrue(tap(50, 19, 50, 19));
    assertTrue(tap(50, 81, 50, 81));
  }

  @Test public void rejectsDragsAndSurfaceTouches() {
    assertFalse(tap(1, 40, 5, 44));
    assertFalse(tap(11, 40, 9, 40));
    assertFalse(tap(9, 40, 10, 40));
    assertFalse(tap(50, 40, 50, 40));
    assertTrue(UiRules.isInsideRect(90, 80, 10, 20, 90, 80));
  }
}
