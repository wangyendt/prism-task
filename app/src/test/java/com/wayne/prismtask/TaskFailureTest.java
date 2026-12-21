package com.wayne.prismtask;

import static org.junit.Assert.*;
import org.json.JSONObject;
import org.junit.Test;

public class TaskFailureTest {
  @Test public void unsupportedReasoningNamesTheCombination() {
    String message = TaskFailure.describe("DIRECT_UNSUPPORTED_REASONING", "gpt-6.1-sol", "ultra");
    assertTrue(message.contains("gpt-6.1-sol + ultra"));
    assertTrue(message.contains("不支持"));
    assertTrue(message.contains("日后仍可再次尝试"));
  }
  @Test public void transientFailuresAreNotClassifiedAsUnsupported() {
    for (String code : new String[]{"DIRECT_RATE_LIMITED", "DIRECT_AUTH_FAILED", "DIRECT_TRANSPORT_ERROR", "DIRECT_SERVER_ERROR"}) {
      String message = TaskFailure.describe(code, "gpt-6.1-sol", "ultra");
      assertFalse(message.startsWith("当前接口不支持"));
    }
  }
  @Test public void rawErrorMessagesAndCredentialLikeCodesAreNeverReflected() {
    assertEquals("FAILED", TaskFailure.code("Bearer private-secret-value"));
    String message = TaskFailure.describe("Bearer private-secret-value", "id\nAuthorization: Bearer secret", "ultra");
    assertFalse(message.contains("private-secret-value"));
    assertFalse(message.contains("Authorization"));
  }
  @Test public void codexCodesAndScrubbedDetailArePreserved() throws Exception {
    String explanation = "抱歉，本次图片生成请求被系统拦截，未能生成角色参考图。";
    String mapped = TaskFailure.describe("DIRECT_EMPTY_IMAGE", "model", null);
    assertTrue(mapped.contains("版权 IP")); assertTrue(mapped.contains("本地图像模型"));
    assertEquals("任务处理超时，请缩短内容或稍后重试", TaskFailure.describe("DIRECT_TIMEOUT", "model", null));
    assertEquals("服务繁忙或触发频率限制，请稍后重试", TaskFailure.describe("RATE_LIMITED", "model", null));
    assertEquals("凭证无效或已过期，请更新连接设置", TaskFailure.describe("AUTH_ERROR", "model", null));
    JSONObject raw = new JSONObject().put("error", new JSONObject().put("code", "DIRECT_EMPTY_IMAGE")
        .put("details", new JSONObject().put("text", explanation + " private-fixture-token\nTraceback: /private/path.py")));
    JSONObject result = TaskFailure.failureResult(new JSONObject().put("result", raw), "model", null, "private-fixture-token");
    assertEquals("DIRECT_EMPTY_IMAGE", result.getString("errorCode"));
    assertTrue(result.getString("errorDetail").startsWith(explanation));
    assertTrue(result.getString("errorMessage").startsWith(mapped));
    assertTrue(result.getString("errorMessage").contains(explanation));
    assertFalse(result.toString().contains("private-fixture-token")); assertFalse(result.toString().contains("Traceback"));
    assertFalse(result.toString().contains("path.py"));
    assertEquals(explanation, TaskFailure.scrubDetail(explanation + " Authorization: Bearer secret-key"));
    assertEquals(explanation, TaskFailure.scrubDetail(explanation + " C:\\private\\path.java"));
    assertEquals(300, TaskFailure.scrubDetail("说明".repeat(200)).length());
    assertEquals("", TaskFailure.scrubDetail("Traceback: /private/path"));
    for (String codeField : new String[]{"errorCode", "code"}) {
      JSONObject response = new JSONObject().put("result", new JSONObject().put(codeField, "DIRECT_TIMEOUT")
          .put("details", new JSONObject().put("text", explanation)));
      assertEquals("DIRECT_TIMEOUT", TaskFailure.failureResult(response, "model", null).getString("errorCode"));
    }
    assertEquals("BUSY", TaskFailure.failureResult(new JSONObject().put("errorCode", "BUSY"), "model", null).getString("errorCode"));
  }
  @Test public void imageSelectionAndWireNeverBlockOrSubstituteUltra() throws Exception {
    assertNull(Protocol.imageSelectionError("gpt-6.1-sol"));
    var body = Protocol.request("paint", "gpt-6.1-sol", "ultra", null, true, "auto", "auto");
    assertEquals("gpt-6.1-sol", body.getString("model"));
    assertEquals("ultra", body.getString("reasoning"));
    assertNull(Protocol.imageSelectionError("future-model"));
    assertNotNull(Protocol.imageSelectionError(""));
  }
}
