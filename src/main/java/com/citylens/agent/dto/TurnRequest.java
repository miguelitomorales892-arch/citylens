package com.citylens.agent.dto;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 单轮输入。仅在当前请求中使用，禁止缓存或记录到日志。 */
public record TurnRequest(
    String clientTurnId,
    String sessionId,
    long expectedVersion,
    String operation,
    String argument,
    String message,
    String listVersion,
    Location location) {
  public record Location(double x, double y) {
    @Override
    public String toString() {
      return "Location[redacted]";
    }
  }

  public static final int MAX_BYTES = 8192;
  private static final Pattern ID = Pattern.compile("[1-9][0-9]{12}-[a-zA-Z0-9_-]{16,64}");
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  public static String turnId(String value) {
    require(value != null && ID.matcher(value).matches());
    return value;
  }

  public static TurnRequest parse(byte[] bytes) {
    require(bytes.length > 0 && bytes.length <= MAX_BYTES);
    try {
      String body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      JsonNode root = JSON.readTree(body);
      require(root.isObject() && root.has("message") != root.has("action"));
      String id = turnId(text(root, "clientTurnId"));
      String session = "";
      long version = -1;
      if (root.has("sessionId")) {
        session = text(root, "sessionId");
        require(session.matches("[0-9a-f]{32}"));
        JsonNode v = root.path("expectedVersion");
        require(v.isIntegralNumber() && v.canConvertToInt() && v.intValue() >= 0);
        version = v.longValue();
      }
      int fields = session.isEmpty() ? 2 : 4;
      String list = "";
      Location point = null;
      if (root.has("listVersion") || root.has("location")) {
        require(root.has("message") && !session.isEmpty());
        if (root.has("listVersion")) {
          list = text(root, "listVersion");
          require(list.matches("[0-9a-f]{32}"));
          fields++;
        }
        if (root.has("location")) {
          JsonNode at = root.path("location");
          require(
              at.isObject()
                  && at.size() == 2
                  && at.path("x").isNumber()
                  && at.path("y").isNumber());
          point = new Location(at.path("x").doubleValue(), at.path("y").doubleValue());
          require(Math.abs(point.x()) <= 180 && Math.abs(point.y()) <= 90);
          fields++;
        }
      }
      require(root.size() == fields);
      if (root.has("message")) {
        String message = text(root, "message");
        require(!message.isBlank() && message.codePointCount(0, message.length()) <= 1000);
        require(
            message
                .codePoints()
                .noneMatch(c -> Character.isISOControl(c) || (c >= 0xd800 && c <= 0xdfff)));
        return new TurnRequest(id, session, version, "message", "", message, list, point);
      }
      JsonNode action = root.path("action");
      require(action.isObject());
      String type = text(action, "type");
      String argument = "";
      switch (type) {
        case "grant", "revoke" -> {
          argument = text(action, "scope");
          require(action.size() == 2 && Set.of("location", "profile").contains(argument));
        }
        case "select_order", "diagnose_order", "diagnose_request", "diagnose_voucher" -> {
          require(action.size() == 2);
          String field =
              switch (type) {
                case "diagnose_request" -> "requestId";
                case "diagnose_voucher" -> "voucherId";
                default -> "orderId";
              };
          argument = identifier(action, field);
        }
        case "compare_requests" -> {
          require(action.size() == 3);
          argument = identifier(action, "requestId") + ":" + identifier(action, "secondRequestId");
        }
        case "recent_orders" -> require(action.size() == 1);
        // 选择器独立读取，不能借此修改当前对话或传入其他人的查询条件。
        case "order_options" -> require(session.isEmpty() && action.size() == 1);
        case "clear" -> {
          if (session.isEmpty()) {
            argument = turnId(text(action, "targetTurnId"));
            require(action.size() == 2 && !argument.equals(id));
          } else {
            require(action.size() == 1);
          }
        }
        default -> throw new TurnFailure(400);
      }
      return new TurnRequest(id, session, version, type, argument, "", "", null);
    } catch (JacksonException | CharacterCodingException | NumberFormatException invalid) {
      throw new TurnFailure(400);
    }
  }

  private static String identifier(JsonNode node, String name) {
    String id = text(node, name);
    require(id.matches("[1-9][0-9]{0,18}"));
    Long.parseLong(id);
    return id;
  }

  private static String text(JsonNode parent, String field) {
    JsonNode value = parent.path(field);
    require(value.isString());
    return value.stringValue();
  }

  private static void require(boolean condition) {
    if (!condition) {
      throw new TurnFailure(400);
    }
  }

  @Override
  public String toString() {
    return "TurnRequest[redacted]";
  }
}
