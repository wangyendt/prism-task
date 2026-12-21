package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.File;
import java.util.*;
import org.junit.Test;

public class WorkflowImageImportTest {
  @Test public void characterNamesUseFilenameStemWithNumberedFallback() {
    assertEquals("小鹿", WorkflowDrafts.defaultCharacterName(" 小鹿.png ", 1));
    assertEquals("Captain.v2", WorkflowDrafts.defaultCharacterName("Captain.v2.JPG", 2));
    assertEquals("角色", WorkflowDrafts.defaultCharacterName("角色", 3));
    assertEquals("角色 4", WorkflowDrafts.defaultCharacterName(".jpeg", 4));
    assertEquals("角色 5", WorkflowDrafts.defaultCharacterName("   ", 5));
    assertEquals("角色 6", WorkflowDrafts.defaultCharacterName(null, 6));
    assertEquals("角色 7", WorkflowDrafts.defaultCharacterName("IMAGE.PNG", 7));
    assertEquals("角色 8", WorkflowDrafts.defaultCharacterName("blob", 8));
    assertEquals("兔子", new WorkflowDrafts.NamedImage("兔子.webp", new File("prepared.jpg")).name(9));
  }

  @Test public void namedSlotsStartWithClickedSlotThenOnlyEmptyImageSlots() {
    var draft = new MediaStudioSection.Draft();
    var original = new MediaPayload.Slot(new File("original.jpg"), "image/jpeg");
    assertEquals(List.of("last","first"), MediaStudioSection.imageDestinationSlots("first_last",draft,"last"));
    assertEquals(List.of("partner","actor"), MediaStudioSection.imageDestinationSlots("multi_image",draft,"partner"));
    draft.slots.put("first",original);
    assertEquals(List.of("last"), MediaStudioSection.imageDestinationSlots("first_last",draft,"last"));
    assertEquals(List.of("first","last"), MediaStudioSection.imageDestinationSlots("first_last",draft,"first"));
    draft.slots.clear();
    draft.profile="depth";
    draft.slots.put("partner",original);
    draft.slots.put("depth",original);
    assertEquals(List.of("depth","actor","scene"), MediaStudioSection.imageDestinationSlots("reference_video",draft,"depth"));
    draft.mode="wan_refine";
    draft.slots.clear();
    draft.slots.put("ref0",original);
    assertEquals(List.of("actor","ref1","ref2","ref3","ref4"), MediaStudioSection.imageDestinationSlots("video.studio",draft,"actor"));
    assertEquals(List.of("actor"), MediaStudioSection.imageDestinationSlots("motion_transfer",draft,"actor"));
    assertTrue(MediaStudioSection.imageDestinationSlots("motion_transfer",draft,"first").isEmpty());
  }
}
