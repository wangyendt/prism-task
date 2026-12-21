package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import org.json.*;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class VoiceLibraryTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test public void crudAndAtomicPersistence() throws Exception {
    File base=temp.newFolder(), source=temp.newFile("侯亮平.mp3");
    Files.write(source.toPath(),new byte[]{1,2,3});
    VoiceLibrary lib=new VoiceLibrary(base);
    assertEquals("侯亮平",VoiceLibrary.defaultName(source.getName()));
    assertEquals("李宏伟Bowie",VoiceLibrary.defaultName("李宏伟Bowie.wav"));
    VoiceLibrary.Voice v=lib.add("侯亮平","原文","audio/mpeg",source);
    assertEquals(3,v.size());
    assertArrayEquals(new byte[]{1,2,3},Files.readAllBytes(lib.audio(v).toPath()));
    assertEquals(List.of(v),new VoiceLibrary(base).list());
    VoiceLibrary.Voice edited=lib.edit(v.id(),"新名称","参考原文");
    assertEquals(v.filename(),edited.filename());
    assertEquals(List.of(edited),new VoiceLibrary(base).list());
    assertThrows(IllegalArgumentException.class,()->lib.edit(v.id(),"新名称","x".repeat(1001)));
    assertEquals(List.of(edited),new VoiceLibrary(base).list());
    File wav=temp.newFile("replacement.wav");Files.write(wav.toPath(),new byte[]{4,5});
    VoiceLibrary.Voice replaced=lib.replace(v.id(),"名称","原文","audio/wav",wav);
    assertEquals(v.id(),replaced.id());assertFalse(lib.audio(v).exists());
    assertEquals(List.of(replaced),new VoiceLibrary(base).list());
    assertEquals(1,new File(base,"voices").list().length);
    assertEquals(2,base.list().length);
    lib.delete(v.id());
    assertFalse(lib.audio(replaced).exists());
    assertTrue(new VoiceLibrary(base).list().isEmpty());
  }

  @Test public void clonePayloadAndRetrySnapshotRequireConsentAndAudio() throws Exception {
    JSONObject job=new JSONObject().put("task","audio.clone").put("prompt","朗读").put("prompt_text","参考")
        .put("seed",42).put("consent",true);
    JSONObject envelope=MediaProtocol.studioJob(job);
    assertEquals("studio",envelope.getString("kind"));
    File history=temp.newFolder(), audio=new File(history,"reference-audio.wav");
    Files.write(audio.toPath(),new byte[]{1,2,3});
    File payload=temp.newFile();
    MediaPayload.write(payload,envelope,Map.of("audio",new MediaPayload.Slot(audio,"audio/wav")));
    JSONObject sent=new JSONObject(new String(Files.readAllBytes(payload.toPath()),java.nio.charset.StandardCharsets.UTF_8));
    assertEquals("AQID",sent.getJSONObject("files").getJSONObject("audio").getString("data"));
    assertThrows(java.io.IOException.class,()->MediaPayload.write(payload,envelope,Map.of()));
    assertThrows(java.io.IOException.class,()->MediaPayload.write(payload,envelope,Map.of("audio",new MediaPayload.Slot(audio,"image/png"))));
    JSONObject snapshot=MediaProtocol.replaySnapshot(envelope,List.of());
    assertFalse(snapshot.getJSONObject("job").has("consent"));
    assertThrows(IllegalArgumentException.class,()->MediaProtocol.studioJob(snapshot.getJSONObject("job")));
    snapshot.getJSONObject("job").put("consent",true);
    assertEquals("audio.clone",MediaProtocol.studioJob(snapshot.getJSONObject("job")).getJSONObject("job").getString("task"));
    PrismApp.Job saved=new PrismApp.Job();
    saved.id="clone";saved.base="https://example.test";saved.url=saved.base+"/v1/jobs/clone";
    saved.kind="studio";saved.engine="media";saved.status="failed";saved.mode="text";saved.prompt="朗读";
    saved.model="audio.clone";saved.task="audio.clone";saved.references.add(audio);
    saved.retrySpec=new JSONObject().put("type","media").put("kind","studio").put("body",snapshot)
      .put("fileSlots",new JSONObject().put("audio",new JSONObject().put("filename",audio.getName()).put("mime","audio/wav")));
    assertTrue(PrismApp.canRetry(PrismApp.Job.parse(saved.json(),history),history));
    MediaStudioSection.Draft draft=new MediaStudioSection.Draft();draft.cloneVoice=true;
    assertEquals(List.of("audio"),MediaStudioSection.required("tts",draft));
    Files.delete(audio.toPath());
    assertFalse(PrismApp.canRetry(saved,history));
  }
}
