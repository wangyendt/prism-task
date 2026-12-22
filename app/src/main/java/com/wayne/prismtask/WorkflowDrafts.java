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
  // App-owned so a recreated activity can still stop the remaining stages.
  ScriptRun scriptRun;
  static final class ScriptRun {
    String stage = "正在准备参考素材";
    boolean stopped;
  }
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
    String upscaleMode = "restore", seed = "", videoModel = "h3";
    final List<MediaProtocol.LoraSelection> loras = new ArrayList<>();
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
    String engine = "codex", profile = "", systemPrompt = "";
    final Codex codex = new Codex();
    int maxTokens = 2048;
    boolean thinking, restoredModel, twoStage = true, showSystem;
    TextEngine copy() {
      TextEngine t = new TextEngine();
      t.engine = engine; t.profile = profile; t.systemPrompt = systemPrompt; t.twoStage = twoStage;
      t.maxTokens = maxTokens; t.thinking = thinking; t.restoredModel = restoredModel;
      t.codex.model = codex.model; t.codex.effort = codex.effort; t.codex.manual = codex.manual;
      return t;
    }
    String effectiveSystem(String kind) {
      return systemPrompt.isBlank() ? defaultWorkflowSystemPrompt(kind) : systemPrompt.strip();
    }
    void raiseScriptTokens(int seconds, int count) {
      maxTokens = Math.max(maxTokens, minimumScriptMaxTokens(seconds, count));
    }
  }

  /** A frozen composer input keeps the reference numbering and prose stable across both jobs. */
  record ScriptInput(String premise, String style, boolean kids, int seconds, int count,
      List<DirectorCharacter> characters, Map<String,String> descriptions) {
    ScriptInput { characters = List.copyOf(characters); descriptions = Map.copyOf(descriptions); }
    String kind() { return kids ? "kids" : "director"; }
    String prompt(ScriptOutline outline) {
      if (outline != null) return buildScriptFromOutlinePrompt(premise, characters, seconds, count, style, kids, descriptions, outline);
      return kids ? buildKidsExpansionPrompt(premise, characters, seconds, count, style, descriptions)
          : buildDirectorScriptPrompt(premise, characters, seconds, count, style, descriptions);
    }
    String outlinePrompt() {
      return buildScriptOutlinePrompt(premise, characters, seconds, count, style, kids, descriptions);
    }
  }
  private Map<String,String> appearanceDescriptions(List<DirectorCharacter> characters, Map<String,String> custom) {
    Map<String,String> descriptions = new LinkedHashMap<>();
    for (DirectorCharacter c : characters) {
      String value = custom.getOrDefault(c.id(), "");
      if (value.isBlank() && c.libraryId() != null)
        value = libraryEntries.stream().filter(item -> item.id().equals(c.libraryId()))
            .map(CharacterLibrary.Character::prompt).filter(Objects::nonNull).findFirst().orElse("");
      if (!value.isBlank()) descriptions.put(c.id(), value);
    }
    return descriptions;
  }
  ScriptInput scriptInput(WorkflowDrafts.Script s) {
    return new ScriptInput(s.premise, s.style, "kids".equals(s.target), s.seconds, s.shotCount,
        s.characters, appearanceDescriptions(s.characters, s.descriptions));
  }
  ScriptInput storyInput(WorkflowDrafts.Kids k) {
    List<DirectorCharacter> chars = storyCharacters(k);
    return new ScriptInput(k.premise, "温暖的儿童动画", true, k.seconds, k.shotCount,
        chars, appearanceDescriptions(chars, k.descriptions));
  }
  List<DirectorCharacter> storyCharacters(WorkflowDrafts.Kids k) {
    List<DirectorCharacter> all = new ArrayList<>(k.temporary);
    for (DirectorCharacter ch : libraryCharacters) if (all.stream().noneMatch(c -> c.id().equals(ch.id()))) all.add(ch);
    List<DirectorCharacter> selected = new ArrayList<>();
    for (String id : k.selectedIds) {
      all.stream().filter(c -> c.id().equals(id)).findFirst().ifPresent(selected::add);
    }
    return selected;
  }
  /** The core signature intentionally excludes the text engine/model/thinking. */
  record LastOutline(ScriptOutline outline, ScriptInput signature) {
    ScriptOutline matching(ScriptInput current) { return signature.equals(current) ? outline : null; }
  }
  static ScriptOutline matchingOutline(LastOutline saved, ScriptInput current) {
    return saved == null ? null : saved.matching(current);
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
    final Map<String,String> descriptions = new LinkedHashMap<>();
    String premise = "";
    int seconds = 10, shotCount;
    boolean expandStory = true;
    final TextEngine text = new TextEngine();
    final List<DirectorShot> shots = new ArrayList<>();
    ParsedScript parsed;
    LastOutline lastOutline;
    void clearShots() { shots.clear(); parsed = null; }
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
    Map<String,String> generatedDescriptions = Map.of();
    String generatedPremise = "";
    int generatedSeconds = 10;
    final TextEngine text = new TextEngine();
    ParsedScript parsed;
    LastOutline lastOutline;
  }
}
