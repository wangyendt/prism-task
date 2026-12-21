package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.nio.file.*;
import java.util.*;
import org.junit.Test;

public class PhaseThreeUiTest {
  @Test public void detectsActualDouyinShareUrlsOnly() {
    assertTrue(UiRules.hasDouyinUrl("3.02 04/17 分享 https://v.douyin.com/t8QILquOxKk/ 复制打开"));
    assertTrue(UiRules.hasDouyinUrl("https://www.DOUYIN.com/video/123"));
    assertTrue(UiRules.hasDouyinUrl("链接：http://douyin.com/123。"));
    assertFalse(UiRules.hasDouyinUrl("douyin.com"));
    assertFalse(UiRules.hasDouyinUrl("https://douyin.com.evil.example/"));
    assertFalse(UiRules.hasDouyinUrl("https://douyin.com@evil.example/"));
    assertFalse(UiRules.hasDouyinUrl("https://example.org/douyin.com/"));
    assertFalse(UiRules.hasDouyinUrl(null));
  }
  @Test public void trimBoundsAreClampedAndStudioIsAtMostTwentySeconds() {
    assertEquals(new UiRules.Trim(0, 5000), UiRules.trim(5000, -5, 99999, false));
    assertEquals(new UiRules.Trim(4900, 5000), UiRules.trim(5000, 5000, 0, false));
    assertEquals(new UiRules.Trim(10000, 30000), UiRules.trim(80000, 10000, 78000, true));
    assertEquals(new UiRules.Trim(0, 50), UiRules.trim(50, 100, -1, true));
    assertThrows(IllegalArgumentException.class, () -> UiRules.trim(0, 0, 0, false));
  }
  @Test public void taskSlotRequirementsMatchMediaContract() {
    var draft = new MediaStudioSection.Draft();
    assertEquals(List.of("actor","partner"), MediaStudioSection.required("multi_image",draft));
    assertEquals(List.of("actor","video"), MediaStudioSection.required("motion_transfer",draft));
    assertEquals(List.of("first","last"),MediaStudioSection.required("first_last",draft));
    assertEquals(List.of("ref0","ref1","ref2","ref3","ref4","ref5"),
        MediaStudioSection.allowed("reference_video",draft));
    assertEquals(List.of("video","ref0"), MediaStudioSection.required("video.studio",draft));
    draft.mode="wan_refine";
    assertTrue(MediaStudioSection.required("video.studio",draft).contains("actor"));
    assertFalse(MediaStudioSection.allowed("video.studio",draft).contains("ref5"));
    draft.mode="refine";
    assertTrue(MediaStudioSection.allowed("video.studio",draft).contains("audio_source"));
    draft.mode="upscale";
    assertEquals(List.of("video"),MediaStudioSection.allowed("video.studio",draft));
  }
  @Test public void fallbackProfilesUseRegisteredCapabilityProfiles() {
    assertEquals(Set.of("flux","qwen","portrait"),MediaStudioSection.fallback("text_to_image").keySet());
    assertEquals(Set.of("flux","qwen","zimage"),MediaStudioSection.fallback("image_to_image").keySet());
    assertEquals(Set.of("wan","tara"),MediaStudioSection.fallback("motion_transfer").keySet());
    assertEquals(Set.of("voxcpm2"),MediaStudioSection.fallback("tts").keySet());
    assertTrue(MediaStudioSection.hasDimensions("text_to_image","flux"));
    assertFalse(MediaStudioSection.hasDimensions("image_to_image","qwen"));
    assertEquals(9,MediaStudioSection.GENERATION.size());
  }
  @Test public void noBackendNameLeaksInUiHelpersOrProductionSource() throws Exception {
    String forbidden="L"+"20";
    assertFalse(UiKit.safe(forbidden+" / "+forbidden.toLowerCase(Locale.ROOT)).toUpperCase(Locale.ROOT).contains(forbidden));
    for (String[] group : MediaStudioSection.GROUPS) for (String task : group) {
      assertFalse(UiKit.task(task).contains(forbidden));
      for (String label : MediaStudioSection.fallback(task).values()) assertFalse(label.contains(forbidden));
    }
    Path root=Files.isDirectory(Path.of("src/main"))?Path.of("src/main"):Path.of("app/src/main");
    assertTrue(Files.isDirectory(root));
    try (var paths=Files.walk(root)) {
      for(Path path:paths.filter(p->p.toString().endsWith(".java")||p.toString().endsWith(".xml")).toList())
        assertFalse(path.toString(),new String(Files.readAllBytes(path),java.nio.charset.StandardCharsets.UTF_8)
            .toUpperCase(Locale.ROOT).contains(forbidden));
    }
  }
}
