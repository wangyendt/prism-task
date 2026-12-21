package com.wayne.prismtask;

import static org.junit.Assert.*;
import java.io.*;
import java.nio.*;
import java.nio.file.Files;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

public class LocalAsrEngineTest {
  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test public void pcmWavWithExtraRiffChunk() throws Exception {
    // RIFF + fmt chunk + odd-length JUNK chunk/padding + data chunk.
    ByteBuffer b = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN);
    b.putInt(0x46464952).putInt(52).putInt(0x45564157);
    b.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1)
        .putInt(16000).putInt(32000).putShort((short) 2).putShort((short) 16);
    b.putInt(0x4b4e554a).putInt(1).put((byte) 7).put((byte) 0);
    b.putInt(0x61746164).putInt(6).putShort((short) -32768).putShort((short) 0).putShort((short) 16384);
    File wav = temp.newFile("speech.wav");
    Files.write(wav.toPath(), b.array());
    assertArrayEquals(new float[]{-1f, 0f, .5f}, LocalAsrEngine.readWav(wav), 0f);
    Files.write(wav.toPath(), new byte[12]);
    assertThrows(IOException.class, () -> LocalAsrEngine.readWav(wav));
  }
}
