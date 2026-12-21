package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

public class CharacterLibraryTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test public void groupsCrudAndReload() throws Exception {
    File base = temp.newFolder(), src = temp.newFile("a.png"), replacement = temp.newFile("b.jpg");
    Files.write(src.toPath(), new byte[]{1, 2, 3});
    Files.write(replacement.toPath(), new byte[]{4, 5, 6});
    CharacterLibrary library = new CharacterLibrary(base);
    library.addGroup("Empty");
    CharacterLibrary.Character item = library.add("Story", "Alice", "blue hair", src, "media");
    assertEquals(List.of("Empty", "Story"), library.listGroups());
    File first = library.image(item);
    assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(first.toPath()));
    item = library.rename(item.id(), "Bob");
    assertEquals("Bob", item.name());
    item = library.edit(item.id(), "Story", "Bob", "green hair");
    assertEquals("green hair", item.prompt());
    library.renameGroup("Story", "IP");
    assertEquals("Bob", library.list("IP").get(0).name());
    item = library.replaceImage(item.id(), replacement);
    assertFalse(first.exists());
    assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(library.image(item).toPath()));
    CharacterLibrary reloaded = new CharacterLibrary(base);
    assertEquals(List.of("Empty", "IP"), reloaded.listGroups());
    assertEquals(item, reloaded.list().get(0));
    assertEquals("media", item.sourceEngine());
    assertTrue(item.createdAt() > 0);
    assertThrows(IllegalArgumentException.class, () -> reloaded.deleteGroup("IP"));
    reloaded.delete(item.id());
    assertFalse(reloaded.image(item).exists());
    reloaded.deleteGroup("IP");
    assertEquals(List.of("Empty"), new CharacterLibrary(base).listGroups());
    assertTrue(new CharacterLibrary(base).list().isEmpty());
  }
}
