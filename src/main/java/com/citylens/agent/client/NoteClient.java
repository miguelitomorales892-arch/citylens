package com.citylens.agent.client;

import com.citylens.agent.client.AgentTransport.Response;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 每轮最多一次限定店铺的检索、一次匿名证据核对。无排队，不接受候选的正文或外部链接。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class NoteClient implements AutoCloseable {
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final ThreadPoolExecutor workers =
      new ThreadPoolExecutor(
          0,
          4,
          30,
          TimeUnit.SECONDS,
          new SynchronousQueue<>(),
          Thread.ofPlatform().name("citylens-notes-", 0).daemon().factory());
  private final URI origin;
  private final String token;

  public NoteClient(
      @Value("${citylens.agent.v2.url:http://v2:8000}") String origin,
      @Value("${citylens.agent.token:}") String token) {
    this.origin = CategoryPlanner.endpoint(origin);
    this.token = token;
  }

  public record Candidate(String noteId, String version, int segment) {}

  public record Shop(String shopId, String status, List<Candidate> candidates) {}

  public record Batch(List<Shop> shops, String method, boolean degraded) {}

  public record Fragment(String id, String text) {}

  public record Change(
      String noteId,
      String shopId,
      String version,
      String operation,
      boolean approved,
      List<String> fragments) {}

  /** 后台任务只有一个调用线程，不占用在线检索的四个名额。 */
  public void index(List<Change> notes) {
    require(
        origin != null && token.matches("[!-~]{1,512}") && !notes.isEmpty() && notes.size() <= 10);
    String id = java.util.UUID.randomUUID().toString().replace("-", "");
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    byte[] body =
        JSON.writeValueAsBytes(
            Map.of(
                "requestId",
                id,
                "indexVersion",
                "i14",
                "expiresAtMs",
                System.currentTimeMillis() + 20000,
                "notes",
                notes));
    try {
      Response response =
          AgentTransport.post(origin.resolve("/v2/agent/index-notes"), token, body, 20000, end);
      var root = parse(response, id, 3);
      var verified = root.path("verified");
      require(
          "i14".equals(root.path("indexVersion").stringValue())
              && verified.isArray()
              && verified.size() == notes.size());
      for (int i = 0; i < notes.size(); i++) {
        var row = verified.get(i);
        require(
            row.isObject()
                && row.size() == 2
                && notes.get(i).noteId().equals(row.path("noteId").stringValue())
                && notes.get(i).version().equals(row.path("version").stringValue()));
      }
    } catch (java.io.IOException failure) {
      throw new IllegalStateException("note index unavailable");
    }
  }

  public Batch retrieve(
      String id, String snapshot, String index, String query, List<String> shops, long deadline) {
    require(!shops.isEmpty() && shops.size() <= 20 && Set.copyOf(shops).size() == shops.size());
    Response response =
        post(
            "retrieve",
            Map.of(
                "requestId",
                id,
                "snapshotVersion",
                snapshot,
                "indexVersion",
                index,
                "query",
                query,
                "shopIds",
                shops,
                "perShopLimit",
                5),
            deadline,
            3200);
    require(
        Set.of("keyword", "hybrid", "vector").contains(response.method())
            && Set.of("true", "false").contains(response.degraded()));
    JsonNode root = parse(response, id, 4);
    require(
        snapshot.equals(root.path("snapshotVersion").stringValue())
            && index.equals(root.path("indexVersion").stringValue()));
    var rows = root.path("shops");
    require(rows.isArray() && rows.size() == shops.size());
    var result = new ArrayList<Shop>();
    var seen = new HashSet<String>();
    for (var row : rows) {
      String shopId = shops.get(result.size());
      require(row.isObject() && row.size() == 3 && shopId.equals(row.path("shopId").stringValue()));
      String status = row.path("status").stringValue();
      require(Set.of("matched", "empty", "failed", "incomplete").contains(status));
      JsonNode hits = row.path("candidates");
      require(hits.isArray() && hits.size() <= 5 && status.equals("matched") == !hits.isEmpty());
      var candidates = new ArrayList<Candidate>();
      for (var hit : hits) {
        String note = hit.path("noteId").stringValue();
        String version = hit.path("version").stringValue();
        var segment = hit.path("segment");
        require(
            hit.isObject()
                && hit.size() == 3
                && note != null
                && note.matches("[1-9][0-9]{0,18}")
                && seen.add(note)
                && version != null
                && version.matches("[1-9][0-9]{0,18}")
                && segment.isIntegralNumber()
                && segment.canConvertToInt()
                && segment.intValue() >= 0);
        candidates.add(new Candidate(note, version, segment.intValue()));
      }
      result.add(new Shop(shopId, status, List.copyOf(candidates)));
    }
    return new Batch(
        List.copyOf(result), response.method(), Boolean.parseBoolean(response.degraded()));
  }

  /** 只接受与原句方向、来源集合均一致的整理结果。漏掉反例或生成新字段时保留 Java 核验结果。 */
  public boolean evidence(
      String id, String feature, List<Fragment> fragments, String verdict, long deadline) {
    Response response =
        post(
            "evidence",
            Map.of("requestId", id, "feature", feature, "fragments", fragments),
            deadline,
            1300);
    var root = parse(response, id, 3);
    var refs = root.path("fragmentIds");
    require(refs.isArray() && refs.size() == fragments.size());
    var unmatched = new HashSet<String>();
    fragments.forEach(f -> unmatched.add(f.id()));
    for (var ref : refs) {
      require(unmatched.remove(ref.stringValue()));
    }
    return unmatched.isEmpty() && verdict.equals(root.path("verdict").stringValue());
  }

  private Response post(
      String operation, Map<String, Object> body, long turnDeadline, int maximumMs) {
    require(origin != null && token.matches("[!-~]{1,512}"));
    long deadline =
        Math.min(turnDeadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maximumMs));
    require(deadline - System.nanoTime() > TimeUnit.MILLISECONDS.toNanos(25));
    Future<Response> task =
        workers.submit(
            () -> {
              int ms = (int) TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
              require(ms > 25);
              var request = new java.util.HashMap<>(body);
              if (operation.equals("retrieve")) {
                request.put("remainingMs", ms);
              }
              return AgentTransport.post(
                  origin.resolve("/v2/agent/" + operation),
                  token,
                  JSON.writeValueAsBytes(request),
                  ms,
                  deadline);
            });
    try {
      return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException();
    } catch (TimeoutException | ExecutionException e) {
      throw new IllegalStateException();
    } finally {
      task.cancel(true);
    }
  }

  private static JsonNode parse(Response response, String id, int fields) {
    JsonNode root = JSON.readTree(response.body());
    require(
        root.isObject()
            && root.size() == fields
            && id.equals(root.path("requestId").stringValue()));
    return root;
  }

  private static void require(boolean valid) {
    if (!valid) {
      throw new IllegalArgumentException();
    }
  }

  @PreDestroy
  @Override
  public void close() {
    workers.shutdownNow();
  }
}
