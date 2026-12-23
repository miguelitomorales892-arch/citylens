package com.citylens.agent.client;

import com.citylens.agent.dto.ShopPlan;
import com.citylens.agent.security.DiscoveryQuestion;
import com.citylens.agent.security.PublicQuestion;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 单轮只允许一次分类解析。独立、有界、无排队的执行器不携带 MVC 登录上下文。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class CategoryPlanner {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final ThreadPoolExecutor pool =
      new ThreadPoolExecutor(
          0,
          8,
          30,
          TimeUnit.SECONDS,
          new SynchronousQueue<>(),
          Thread.ofPlatform().name("citylens-plan-", 0).daemon().factory());
  private final URI endpoint;
  private final String token;
  private final int timeout;
  private int failures;
  private int active;
  private long openUntil;
  private boolean probing;

  public CategoryPlanner(
      @Value("${citylens.agent.v2.url:http://v2:8000}") String origin,
      @Value("${citylens.agent.token:}") String token,
      @Value("${citylens.agent.v2.timeout.ms:2500}") String timeout) {
    this.endpoint = endpoint(origin);
    this.token = token;
    this.timeout =
        timeout.matches("[1-9][0-9]{0,3}") ? Math.min(2500, Integer.parseInt(timeout)) : 2500;
  }

  static URI endpoint(String origin) {
    // 来源仅取服务端内网配置，不接受用户提供的 URL、凭据、路径或重定向。
    if (!origin.matches(
        "http://(?:[a-zA-Z][a-zA-Z0-9-]{0,62}|127\\.0\\.0\\.1):[1-9][0-9]{0,4}/?")) {
      return null;
    }
    URI uri = URI.create(origin);
    return uri.getPort() <= 65535 ? uri.resolve("/v2/agent/plan") : null;
  }

  private synchronized boolean allowed() {
    if (openUntil != 0) {
      if (System.nanoTime() < openUntil || active > 0) {
        return false;
      }
      probing = true;
    }
    active++;
    return true;
  }

  private synchronized void observe(boolean success, boolean attempted) {
    active--;
    // 熔断前已在途的请求即使成功，也不能代替冷却后的单次探测。
    if (openUntil != 0 && !probing) {
      return;
    }
    probing = false;
    if (!attempted) {
      return;
    }
    if (success) {
      openUntil = 0;
      failures = 0;
    } else if (++failures >= 3) {
      openUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    }
  }

  public ShopPlan plan(String requestId, String question, long remainingMs, boolean discovery) {
    int budget = (int) Math.min(timeout, Math.max(0, remainingMs));
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget);
    if (endpoint == null
        || !token.matches("[!-~]{1,512}")
        || budget <= 50
        || !(discovery
            ? DiscoveryQuestion.accepts(question.strip())
            : PublicQuestion.route(question).equals("public"))
        || !allowed()) {
      return ShopPlan.result("unavailable");
    }
    Future<ShopPlan> task = null;
    boolean success = false;
    try {
      task = pool.submit(() -> exchange(requestId, question.strip(), deadline, discovery));
      ShopPlan result = task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      success = true;
      return result;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RejectedExecutionException busy) {
      return ShopPlan.result("limited");
    } catch (TimeoutException | ExecutionException failed) {
      // 下游超时、错误正文及网络异常一律不输出，不重试已发请求。
    } finally {
      if (task != null && !success) {
        task.cancel(true);
      }
      observe(success, task != null);
    }
    return ShopPlan.result("unavailable");
  }

  private ShopPlan exchange(String id, String question, long deadline, boolean discovery)
      throws IOException {
    int budget = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    if (budget <= 50) {
      throw new IOException();
    }
    byte[] body =
        JSON.writeValueAsBytes(
            Map.of(
                "requestId",
                id,
                "question",
                question,
                "conditions",
                Map.of(),
                "allowedIntents",
                List.of(discovery ? "find_shops" : "list_categories"),
                "remainingMs",
                budget));
    byte[] bytes = AgentTransport.post(endpoint, token, body, budget, deadline).body();
    return discovery ? ShopPlan.decode(bytes, id) : ShopPlan.result(validate(bytes, id));
  }

  public static String validate(byte[] bytes, String id) {
    if (bytes.length > 32768) {
      throw new IllegalArgumentException();
    }
    try {
      JsonNode root = JSON.readTree(bytes);
      if (root.isObject() && id.equals(root.path("requestId").stringValue())) {
        if (root.size() == 4
            && "list_categories".equals(root.path("intent").stringValue())
            && root.path("set").isObject()
            && root.path("set").isEmpty()
            && root.path("clear").isArray()
            && root.path("clear").isEmpty()) {
          return "categories";
        }
        if (root.size() == 3
            && "clarify".equals(root.path("intent").stringValue())
            && "unsupported".equals(root.path("reason").stringValue())) {
          return "clarify";
        }
      }
    } catch (JacksonException malformed) {
      // 统一拒绝异常内容，调用方只能接收受控结果。
    }
    throw new IllegalArgumentException();
  }

  @PreDestroy
  void shutdown() {
    pool.shutdownNow();
  }
}
