package com.citylens.agent.checkout;

import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.dto.TurnRequest;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 本人直接提交选券定位或确认凭据。请求不接受用户号、报价、模型输出或交易指令。 */
public final class CheckoutInput {
  public static final int MAX_BYTES = 1024;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private CheckoutInput() {}

  public record Selection(
      String clientTurnId,
      String sessionId,
      long version,
      String listVersion,
      long shopId,
      long voucherId) {
    @Override
    public String toString() {
      return "Selection[redacted]";
    }
  }

  public record Keys(String draftId, String idempotencyKey, String proof) {
    @Override
    public String toString() {
      return "Keys[redacted]";
    }
  }

  private static JsonNode parse(byte[] body, int fields) {
    try {
      require(body.length > 0 && body.length <= MAX_BYTES);
      var root =
          JSON.readTree(
              StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
      require(root.isObject() && root.size() == fields);
      return root;
    } catch (CharacterCodingException | RuntimeException invalid) {
      throw new TurnFailure(400);
    }
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new TurnFailure(400);
    }
  }

  private static String value(JsonNode node, String key) {
    var field = node.path(key);
    require(field.isString());
    return field.stringValue();
  }

  private static String key(JsonNode node, String name) {
    String str = value(node, name);
    require(str.matches("[0-9a-f]{32}"));
    return str;
  }

  private static long id(JsonNode node, String name) {
    String str = value(node, name);
    require(str.matches("[1-9][0-9]{0,18}"));
    try {
      return Long.parseLong(str);
    } catch (NumberFormatException invalid) {
      throw new TurnFailure(400);
    }
  }

  public static Selection selection(byte[] body) {
    var root = parse(body, 6);
    var v = root.path("version");
    require(v.isIntegralNumber() && v.canConvertToInt() && v.intValue() > 0);
    return new Selection(
        TurnRequest.turnId(value(root, "clientTurnId")),
        key(root, "sessionId"),
        v.longValue(),
        key(root, "listVersion"),
        id(root, "shopId"),
        id(root, "voucherId"));
  }

  public static Keys keys(byte[] body, boolean commit) {
    var root = parse(body, commit ? 3 : 2);
    return new Keys(
        key(root, "draftId"), key(root, "idempotencyKey"), commit ? key(root, "proof") : null);
  }
}
