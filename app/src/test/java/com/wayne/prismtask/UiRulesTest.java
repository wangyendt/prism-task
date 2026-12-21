package com.wayne.prismtask;

import static org.junit.Assert.*;
import org.junit.Test;

public class UiRulesTest {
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
