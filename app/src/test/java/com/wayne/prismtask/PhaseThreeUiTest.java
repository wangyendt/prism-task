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
  @Test public void trimBoundsAreClampedByMode() {
    long normal=MediaProtocol.videoLimits(null,null).durationMs();
    long wan=MediaProtocol.videoLimits(null,"wan_refine").durationMs();
    assertEquals(new UiRules.Trim(0, 5000), UiRules.trim(5000, -5, 99999, normal));
    assertEquals(new UiRules.Trim(4900, 5000), UiRules.trim(5000, 5000, 0, normal));
    assertEquals(new UiRules.Trim(10000, 30000), UiRules.trim(80000, 10000, 78000, wan));
    assertEquals(new UiRules.Trim(0, 50), UiRules.trim(50, 100, -1, wan));
    assertThrows(IllegalArgumentException.class, () -> UiRules.trim(0, 0, 0, normal));
    for(String mode:List.of("swap","refine","upscale")) {
      long streaming=MediaProtocol.videoLimits(null,mode).durationMs();
      assertEquals(new UiRules.Trim(0, 39600), UiRules.trim(39600, 0, 39600, streaming));
      assertEquals(new UiRules.Trim(10000, 310000), UiRules.trim(400000, 10000, 400000, streaming));
    }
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
  @Test public void referenceBatchUsesOnlyReferenceKeysAndRemovalCompactsOrder() {
    var draft = new MediaStudioSection.Draft();
    draft.mode="wan_refine";
    assertEquals(List.of("ref0","ref1","ref2","ref3","ref4"),
        MediaStudioSection.emptyReferenceSlots("video.studio",draft));
    var first=new MediaPayload.Slot(new java.io.File("first.jpg"),"image/jpeg");
    var second=new MediaPayload.Slot(new java.io.File("second.jpg"),"image/jpeg");
    var third=new MediaPayload.Slot(new java.io.File("third.jpg"),"image/jpeg");
    draft.slots.put("ref0",first);draft.slots.put("ref1",second);draft.slots.put("ref2",third);
    draft.slots.put("actor",second);draft.consent=true;
    assertEquals(List.of("ref3","ref4"),MediaStudioSection.emptyReferenceSlots("video.studio",draft));
    MediaStudioSection.removeReference("video.studio",draft,"ref1");
    assertSame(first,draft.slots.get("ref0"));assertSame(third,draft.slots.get("ref1"));
    assertSame(second,draft.slots.get("actor"));assertFalse(draft.slots.containsKey("ref2"));
    assertFalse(draft.consent);
    assertEquals(List.of("ref2","ref3","ref4"),MediaStudioSection.emptyReferenceSlots("video.studio",draft));
    assertEquals(List.of("ref2","ref3","ref4","ref5"),MediaStudioSection.emptyReferenceSlots("reference_video",draft));
    // Late batch completion fills newly vacated keys without exceeding the Studio limit.
    draft.consent=true;
    assertEquals(3,MediaStudioSection.appendReferences("video.studio",draft,List.of(first,second,third,first)));
    assertSame(first,draft.slots.get("ref2"));assertSame(second,draft.slots.get("ref3"));assertSame(third,draft.slots.get("ref4"));
    assertFalse(draft.consent);assertFalse(draft.slots.containsKey("ref5"));
    assertTrue(MediaStudioSection.emptyReferenceSlots("video.studio",draft).isEmpty());
    draft.profile="depth";
    assertTrue(MediaStudioSection.referenceSlots("reference_video",draft).isEmpty());
    draft.mode="upscale";
    assertTrue(MediaStudioSection.referenceSlots("video.studio",draft).isEmpty());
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
