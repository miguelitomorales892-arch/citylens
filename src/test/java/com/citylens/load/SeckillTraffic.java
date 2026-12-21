package com.citylens.load;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** 只向本测试 JVM 的随机回环端口发送请求。每个并发工作线程最多一个未结束的请求。 */
final class SeckillTraffic {
  record Buyer(long user, String token) {}

  private record Reply(long user, long order, int status, long elapsed) {}

  private final HttpClient client;
  private final int port;

  SeckillTraffic(HttpClient client, int port) {
    this.client = client;
    this.port = port;
  }

  private Reply send(URI uri, Buyer buyer) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(uri)
            .header("authorization", buyer.token())
            .timeout(Duration.ofSeconds(20))
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();
    long start = System.nanoTime();
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
    long elapsed = System.nanoTime() - start;
    int status = response.statusCode();
    if (status == 429) {
      return new Reply(buyer.user(), 0, status, elapsed);
    }
    assertEquals(200, status);
    JSONObject body = JSONUtil.parseObj(response.body());
    if (Boolean.TRUE.equals(body.getBool("success"))) {
      long order = Long.parseLong(body.getStr("data"));
      assertTrue(order > 0);
      return new Reply(buyer.user(), order, status, elapsed);
    }
    assertEquals("库存不足", body.getStr("errorMsg"));
    return new Reply(buyer.user(), 0, status, elapsed);
  }

  Map<Long, Long> burst(
      long sku, List<Buyer> buyers, int repeats, int workers, int stock, boolean allowLimit)
      throws Exception {
    URI uri = URI.create("http://127.0.0.1:" + port + "/voucher-order/seckill/" + sku);
    int requests = buyers.size() * repeats;
    CountDownLatch ready = new CountDownLatch(workers);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<?>> tasks = new ArrayList<>();
    Reply[] replies = new Reply[requests];
    long started;
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int worker = 0; worker < workers; worker++) {
        int lane = worker;
        tasks.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  gate.await();
                  for (int i = lane; i < requests; i += workers) {
                    replies[i] = send(uri, buyers.get(i % buyers.size()));
                  }
                  return null;
                }));
      }
      try {
        assertTrue(ready.await(15, TimeUnit.SECONDS));
      } finally {
        started = System.nanoTime();
        gate.countDown();
      }
      for (var task : tasks) {
        task.get();
      }
    }
    double seconds = (System.nanoTime() - started) / 1e9;
    Map<Long, Long> accepted = new HashMap<>();
    int limited = 0;
    int empty = 0;
    int duplicates = 0;
    for (Reply reply : replies) {
      if (reply.status() == 429) {
        limited++;
      } else if (reply.order() == 0) {
        empty++;
      } else {
        Long first = accepted.putIfAbsent(reply.user(), reply.order());
        if (first != null) {
          assertEquals(first.longValue(), reply.order(), "同一用户出现多个订单号");
          duplicates++;
        }
      }
    }
    long[] times = Arrays.stream(replies).mapToLong(Reply::elapsed).sorted().toArray();
    System.out.printf(
        Locale.ROOT,
        "LOAD sku=%d clients=%d users=%d requests=%d stock=%d unique=%d replay=%d"
            + " soldOut=%d limited=%d seconds=%.3f rps=%.1f p50=%.1f p95=%.1f p99=%.1f%n",
        sku,
        workers,
        buyers.size(),
        requests,
        stock,
        accepted.size(),
        duplicates,
        empty,
        limited,
        seconds,
        requests / seconds,
        millis(times, 50),
        millis(times, 95),
        millis(times, 99));
    assertEquals(accepted.size(), new HashSet<>(accepted.values()).size(), "不同用户共用了订单号");
    assertEquals(Math.min(stock, buyers.size()), accepted.size(), "受理用户数不符");
    assertEquals(requests, limited + empty + duplicates + accepted.size());
    for (Reply reply : replies) {
      if (reply.order() == 0 && reply.status() == 200) {
        assertTrue(!accepted.containsKey(reply.user()), "已抢到券的用户重试时被误判为售罄");
      }
    }
    if (!allowLimit) {
      assertEquals(0, limited);
    }
    if (stock >= buyers.size()) {
      assertEquals(0, empty);
    }
    if (repeats > 1) {
      assertTrue(duplicates > 0, "本轮没有覆盖重复受理");
    }
    return accepted;
  }

  private static double millis(long[] times, int percentile) {
    return times[(times.length * percentile + 99) / 100 - 1] / 1e6;
  }
}
