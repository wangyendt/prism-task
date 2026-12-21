package com.wayne.prismtask;

import java.io.File;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import static com.wayne.prismtask.WorkflowProtocol.*;

/** In-memory app-owned drafts, independent of the three single-engine composers. */
final class WorkflowDrafts {
  String tab = "director";
  final Director director = new Director();
  final Kids kids = new Kids();
  final Script script = new Script();
  boolean preparing, working, libraryBusy;
  List<String> groups = List.of();
  List<DirectorCharacter> libraryCharacters = List.of();
  List<CharacterLibrary.Character> libraryEntries = List.of();
  boolean libraryLoaded;
  // Survives activity recreation while a document provider or camera is open.
  Consumer<File> imageReceiver;
  Consumer<List<NamedImage>> imagesReceiver;
  int imageMaxCount;
  record NamedImage(String filename, File file) {
    String name(int number) { return defaultCharacterName(filename, number); }
  }
  static String defaultCharacterName(String filename, int number) {
    String stem = filename == null ? "" : filename.trim();
    int dot = stem.lastIndexOf('.');
    if (dot >= 0) stem = stem.substring(0, dot).trim();
    return stem.isBlank() || stem.matches("(?i:image|blob|photo|picture|素材|相机照片)") ? "角色 " + number : stem;
  }
  record Dictation(Supplier<String> read, Consumer<String> write) {}
  Dictation dictation;

  static class Video {
    int width = 832, height = 480;
    boolean upscaleEnabled;
    String upscaleMode = "restore", seed = "";
  }

  static final class Director extends Video {
    final List<DirectorCharacter> characters = new ArrayList<>();
    final List<DirectorShot> shots = new ArrayList<>(List.of(new DirectorShot("", 124, List.of())));
  }

  static final class Codex {
    String model = "", effort;
    boolean manual;
  }

  static final class TextEngine {
    String engine = "codex", profile = "";
    final Codex codex = new Codex();
    int maxTokens = 2048;
    boolean thinking, restoredModel;
  }

  static final class Kids {
    String group = "", tab = "library", imageEngine = "codex", imageProfile = "flux";
    String characterName = "", appearance = "", imageSize = "1536x1024", imageQuality = "auto";
    int imageWidth = 1024, imageHeight = 1024;
    final Codex imageCodex = new Codex();
    boolean upscaleEnabled;
    String upscaleMode = "restore";
    String ipName = "", ipNotes = "", sheetStyle = "expressions", rosterIp = "", rosterStyle = "";
    int ipCount = 6;
    final TextEngine discoverText = new TextEngine();
    final List<IpCandidate> roster = new ArrayList<>();
    boolean manualOpen, batchActive, batchCancel;
    final Deque<IpCandidate> batchQueue = new ArrayDeque<>();
    int batchTotal, batchDone, batchFailed;
    String batchCurrent = "", batchGroup = "", batchNotes = "";
    ImageSettings batchSettings;
    ImageSettings imageSettings() {
      return new ImageSettings(imageEngine, imageProfile, imageCodex.model, imageCodex.manual,
          imageCodex.effort, imageSize, imageQuality, imageWidth, imageHeight, upscaleEnabled, upscaleMode, sheetStyle);
    }
    final Set<String> selectedIds = new LinkedHashSet<>();
    // Imported script characters can be temporary, independent of the library.
    final List<DirectorCharacter> temporary = new ArrayList<>();
    String premise = "";
    int seconds = 10, shotCount;
    boolean expandStory = true;
    final TextEngine text = new TextEngine();
    final List<DirectorShot> shots = new ArrayList<>();
    final Video video = new Video();
  }

  record ImageSettings(String engine, String profile, String model, boolean manual, String effort,
      String size, String quality, int width, int height, boolean upscale, String upscaleMode, String sheetStyle) {
    ImageSettings withSheetStyle(String style) {
      return new ImageSettings(engine, profile, model, manual, effort, size, quality, width, height, upscale, upscaleMode, style);
    }
  }

  static final class Script {
    String target = "director", premise = "", style = "", raw = "";
    int seconds = 10, shotCount;
    final List<DirectorCharacter> characters = new ArrayList<>();
    final Map<String,String> descriptions = new LinkedHashMap<>();
    List<DirectorCharacter> generatedCharacters = List.of();
    String generatedPremise = "";
    int generatedSeconds = 10;
    final TextEngine text = new TextEngine();
    ParsedScript parsed;
  }
}
