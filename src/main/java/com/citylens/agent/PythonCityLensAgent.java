package com.citylens.agent;

import com.citylens.dto.UserDTO;
import com.citylens.utils.UserHolder;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 本机 Python 联调适配器。无开关时不创建 Bean，不占端口，不接管现有搜索流程。 */
@Service
@ConditionalOnProperty(name = "citylens.agent.enabled", havingValue = "true")
public final class PythonCityLensAgent implements CityLensAgent {
  private static final int MAX_BYTES = 32 * 1024;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final URI endpoint;
  private final String token;
  private final int timeout;

  public PythonCityLensAgent(
      @Value("${citylens.agent.port:8765}") int port,
      @Value("${citylens.agent.token:}") String token,
      @Value("${citylens.agent.timeout-ms:5000}") int timeout) {
    if (port < 1 || port > 65535 || timeout < 1 || timeout > 30000) {
      throw new IllegalArgumentException("Agent 端口或超时设置无效");
    }
    if (token == null || !token.matches("[!-~]+")) {
      throw new IllegalArgumentException("启用联调需要独立的 CITYLENS_AGENT_TOKEN");
    }
    this.endpoint = URI.create("http://127.0.0.1:" + port + "/v1/agent/chat");
    this.token = token;
    this.timeout = timeout;
  }

  @Override
  public Optional<Reply> ask(String question, List<Shop> shops) {
    UserDTO user = UserHolder.getUser();
    if (user == null || user.getId() == null || user.getId() <= 0) {
      throw new IllegalStateException("请先登录");
    }
    if (!validText(question, 1000) || shops == null || shops.size() > 10) {
      throw new IllegalArgumentException("问题或候选门店不符合约定");
    }
    List<Shop> candidates = new ArrayList<>(shops);
    Set<String> allowed = new HashSet<>();
    for (Shop shop : candidates) {
      if (shop == null
          || shop.id() == null
          || !shop.id().matches("[1-9][0-9]{0,18}")
          || !allowed.add(shop.id())
          || !validText(shop.name(), 100)
          || shop.area() == null
          || shop.area().codePointCount(0, shop.area().length()) > 100) {
        throw new IllegalArgumentException("门店摘要不符合约定");
      }
    }

    // 永远不序列化登录对象、会话、订单或完整门店实体。
    String id = UUID.randomUUID().toString();
    try {
      byte[] body =
          JSON.writeValueAsBytes(
              Map.of("requestId", id, "question", question, "shops", candidates));
      if (body.length > MAX_BYTES) {
        throw new IllegalArgumentException("请求体超过 32 KiB");
      }
      return exchange(body, id, allowed);
    } catch (IOException | JacksonException unavailable) {
      // 不向调用方回传上游错误正文，也不在日志中记录对话和凭据。
      return Optional.empty();
    }
  }

  private Optional<Reply> exchange(byte[] body, String id, Set<String> allowed) throws IOException {
    HttpURLConnection connection =
        (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
    try {
      connection.setRequestMethod("POST");
      connection.setInstanceFollowRedirects(false);
      connection.setConnectTimeout(Math.min(timeout, 2000));
      connection.setReadTimeout(timeout);
      connection.setRequestProperty("Authorization", "Bearer " + token);
      connection.setRequestProperty("Content-Type", "application/json");
      connection.setRequestProperty("Accept", "application/json");
      connection.setDoOutput(true);
      connection.setFixedLengthStreamingMode(body.length);
      try (OutputStream output = connection.getOutputStream()) {
        output.write(body);
      }
      String type = connection.getContentType();
      if (connection.getResponseCode() != 200
          || type == null
          || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
        return Optional.empty();
      }
      try (InputStream input = connection.getInputStream()) {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
          return Optional.empty();
        }
        return validate(JSON.readTree(bytes), id, allowed);
      }
    } finally {
      connection.disconnect();
    }
  }

  private static boolean validText(String value, int max) {
    return value != null && !value.isBlank() && value.codePointCount(0, value.length()) <= max;
  }

  private static Optional<Reply> validate(JsonNode node, String id, Set<String> allowed) {
    if (node == null
        || !node.isObject()
        || node.size() != 3
        || !id.equals(node.path("requestId").stringValue())
        || !node.path("answer").isString()
        || !validText(node.path("answer").stringValue(), 4000)
        || !node.path("shopIds").isArray()
        || node.path("shopIds").size() > allowed.size()) {
      return Optional.empty();
    }
    List<String> ids = new ArrayList<>();
    for (JsonNode item : node.path("shopIds")) {
      if (!item.isString() || !allowed.remove(item.stringValue())) {
        return Optional.empty();
      }
      ids.add(item.stringValue());
    }
    return Optional.of(new Reply(node.get("answer").stringValue(), ids));
  }
}
