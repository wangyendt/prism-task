package com.wayne.prismtask;

import android.content.*;
import android.security.keystore.*;
import android.util.Base64;
import java.security.KeyStore;
import java.util.Map;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** Token ciphertext in app-private preferences; non-exportable key in Android Keystore. */
final class Vault {
  private static final String ALIAS = "prism.service.token.v1";
  private final SharedPreferences prefs;

  Vault(Context context) {
    prefs = context.getSharedPreferences("vault", Context.MODE_PRIVATE);
  }

  private SecretKey key() throws Exception {
    KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
    ks.load(null);
    if (!ks.containsAlias(ALIAS)) {
      KeyGenerator generator =
          KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
      generator.init(
          new KeyGenParameterSpec.Builder(
                  ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
              .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
              .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
              .build());
      generator.generateKey();
    }
    return (SecretKey) ks.getKey(ALIAS, null);
  }

  void write(String token) throws Exception {
    write("codex", token);
  }

  private static String field(String slot, String name) {
    return switch (slot) {
      case "codex" -> name;
      case "media", "studio", "llm" -> slot + "_" + name;
      default -> throw new IllegalArgumentException("Invalid credential slot");
    };
  }

  synchronized void write(String slot, String token) throws Exception {
    writeSlots(Map.of(slot, token));
  }

  synchronized void writeSlots(Map<String, String> tokens) throws Exception {
    writeBoundSlots(tokens, null);
  }

  synchronized void writeBoundSlots(Map<String, String> tokens, String endpoint) throws Exception {
    SharedPreferences.Editor editor = prefs.edit();
    for (Map.Entry<String, String> entry : tokens.entrySet()) {
      String slot = entry.getKey(), token = entry.getValue();
      String ivField = field(slot, "iv"), dataField = field(slot, "data");
      if (endpoint != null) editor.putString(field(slot, "endpoint"), endpoint);
      if (token.isEmpty()) {
        editor.remove(ivField).remove(dataField);
        continue;
      }
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key());
      String iv = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP);
      String data = Base64.encodeToString(cipher.doFinal(
          token.getBytes(java.nio.charset.StandardCharsets.UTF_8)), Base64.NO_WRAP);
      editor.putString(ivField, iv).putString(dataField, data);
    }
    if (!editor.commit()) throw new Exception();
  }

  synchronized String readBound(String slot, String endpoint) throws Exception {
    if (!endpoint.equals(prefs.getString(field(slot, "endpoint"), ""))) return "";
    return read(slot);
  }

  String read() throws Exception {
    return read("codex");
  }

  synchronized String read(String slot) throws Exception {
    String data = prefs.getString(field(slot, "data"), null);
    if (data == null) return "";
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(
        Cipher.DECRYPT_MODE,
        key(),
        new GCMParameterSpec(128, Base64.decode(prefs.getString(field(slot, "iv"), ""), Base64.NO_WRAP)));
    return new String(
        cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)),
        java.nio.charset.StandardCharsets.UTF_8);
  }
}
