package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

public class MediaPayloadTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test public void streamsSlotDataAndPadding() throws Exception {
    byte[] data = new byte[65539], other = new byte[13];
    new Random(7).nextBytes(data);
    new Random(8).nextBytes(other);
    File video = temp.newFile(), image = temp.newFile(), output = temp.newFile();
    Files.write(video.toPath(), data);
    Files.write(image.toPath(), other);
    JSONObject job = new JSONObject().put("task", "video.studio").put("consent", true).put("mode", "swap");
    MediaPayload.write(output, MediaProtocol.studioJob(job), Map.of(
        "video", new MediaPayload.Slot(video, "video/mp4"), "ref0", new MediaPayload.Slot(image, "image/png")));
    JSONObject body = new JSONObject(new String(Files.readAllBytes(output.toPath()), java.nio.charset.StandardCharsets.UTF_8));
    assertEquals("studio", body.getString("kind"));
    JSONObject files = body.getJSONObject("files");
    assertEquals(2, files.length());
    assertEquals("video/mp4", files.getJSONObject("video").getString("mime"));
    assertArrayEquals(data, Base64.getDecoder().decode(files.getJSONObject("video").getString("data")));
    assertArrayEquals(other, Base64.getDecoder().decode(files.getJSONObject("ref0").getString("data")));
    assertFalse(body.has("assets"));
  }

  @Test public void llmNeverSendsFiles() throws Exception {
    File output = temp.newFile();
    JSONObject body = MediaProtocol.llmJob("27b", "prompt", 1024, null, false);
    MediaPayload.write(output, body, Map.of());
    JSONObject parsed = new JSONObject(new String(Files.readAllBytes(output.toPath()), java.nio.charset.StandardCharsets.UTF_8));
    assertFalse(parsed.has("files"));
    assertEquals("llm", parsed.getString("kind"));
  }

  @Test public void exceedsEncodedBodyAndPreservesExistingDestination() throws Exception {
    File file = temp.newFile(), output = temp.newFile();
    try (RandomAccessFile sparse = new RandomAccessFile(file, "rw")) { sparse.setLength(48L * 1024 * 1024); }
    Files.write(output.toPath(), new byte[]{7});
    JSONObject job = MediaProtocol.mediaJob(new JSONObject().put("task", "test"), false, null);
    assertThrows(IOException.class, () -> MediaPayload.write(output, job, Map.of("video", new MediaPayload.Slot(file, "video/mp4")),64L*1024*1024));
    assertArrayEquals(new byte[]{7}, Files.readAllBytes(output.toPath()));
    assertEquals(0, Objects.requireNonNull(temp.getRoot().listFiles((dir, name) -> name.endsWith(".part"))).length);
  }

  @Test public void ninetyMiBVideoAndTwoMiBReferenceFitTheNewBody() throws Exception {
    File file = temp.newFile(), output = temp.newFile();
    long size = 90L * 1024 * 1024;
    try (RandomAccessFile sparse = new RandomAccessFile(file, "rw")) { sparse.setLength(size); }
    JSONObject metadata = MediaProtocol.mediaJob(new JSONObject().put("task", "test"), false, null);
    File reference = temp.newFile();
    long referenceSize = 2L*1024*1024;
    try (RandomAccessFile sparse = new RandomAccessFile(reference, "rw")) { sparse.setLength(referenceSize); }
    Map<String,MediaPayload.Slot> slots=new LinkedHashMap<>();
    slots.put("video",new MediaPayload.Slot(file,"video/mp4"));
    slots.put("ref0",new MediaPayload.Slot(reference,"image/png"));
    MediaPayload.write(output, metadata, slots);
    long encoded = 4 * ((size + 2) / 3) + 4 * ((referenceSize + 2) / 3);
    assertTrue(output.length() > encoded);
    assertTrue(output.length() < MediaPayload.MAX_BODY);
    assertEquals(128L*1048576,MediaPayload.MAX_BODY);
    assertEquals(512L*1048576,MediaApi.MAX_ARTIFACT);
    // Do not read the complete JSON into memory; verify its framing and base64 padding.
    try (RandomAccessFile data = new RandomAccessFile(output, "r")) {
      data.seek(data.length() - 5);
      assertEquals('=', data.read());
      assertEquals('"', data.read());
      assertEquals('}', data.read());
      assertEquals('}', data.read());
      assertEquals('}', data.read());
    }
    try (RandomAccessFile sparse = new RandomAccessFile(reference, "rw")) { sparse.setLength(referenceSize+1); }
    assertThrows(IOException.class, () -> MediaPayload.write(output,metadata,slots));
  }

  @Test public void boundedStreamingRejectsExtraBytes() throws Exception {
    ByteArrayOutputStream dest = new ByteArrayOutputStream();
    assertThrows(IOException.class, () -> MediaApi.copyBounded(new ByteArrayInputStream(new byte[32]), dest, 31));
    assertTrue(dest.size() <= 31);
  }
}
