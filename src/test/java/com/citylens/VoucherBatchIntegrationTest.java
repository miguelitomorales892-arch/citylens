package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.utils.CacheClient;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.client.RestTestClient;
import tools.jackson.databind.JsonNode;

@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"citylens.reliability.scheduling-enabled=false", "citylens.cdc.enabled=false"})
class VoucherBatchIntegrationTest {
  @Autowired private RestTestClient http;
  @Autowired private StringRedisTemplate redis;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private CacheClient cache;

  @Test
  void batchEndpointIsPublicAndRejectsInvalidShopIds() {
    assertFalse(get("/voucher/list/batch").path("success").asBoolean());
    assertFalse(get("/voucher/list/batch?ids=1,0").path("success").asBoolean());
    assertTrue(get("/voucher/list/batch?ids=776603").path("data").isEmpty());
  }

  @Test
  void batchPreservesShopAndVoucherOrderAndUsesLiveStockAndAdmission() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher WHERE id BETWEEN 910091 AND 910094", Integer.class));
    String activity = "seckill:activity:910092";
    String stock = "seckill:stock:910092";
    String path = "/voucher/list/batch?ids=776602,776603,776601,776602";
    try {
      jdbc.update(
          "INSERT INTO tb_voucher(id,shop_id,title,pay_value,actual_value,type,status) VALUES "
              + "(910091,776601,'普通券',0,100,0,1),"
              + "(910092,776602,'限时券',20,100,1,1),"
              + "(910093,776602,'已下架',0,100,0,2),"
              + "(910094,776602,'付费券',50,100,0,1)");
      jdbc.update(
          "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
              + "VALUES(910092,3,NOW() - INTERVAL 1 DAY,NOW() + INTERVAL 1 DAY)");
      long now = System.currentTimeMillis();
      redis
          .opsForHash()
          .putAll(
              activity,
              Map.of(
                  "state", "ACTIVE",
                  "begin", String.valueOf(now - 600000),
                  "end", String.valueOf(now + 600000)));
      redis.opsForValue().set(stock, "2");

      JsonNode batch = get(path).path("data");
      assertEquals(3, batch.size());
      assertEquals(910092L, batch.path(0).path("id").asLong());
      assertEquals(776602L, batch.path(0).path("shopId").asLong());
      assertEquals(3, batch.path(0).path("stock").asInt());
      assertTrue(batch.path(0).path("orderable").asBoolean());
      assertEquals(910094L, batch.path(1).path("id").asLong());
      assertEquals(910091L, batch.path(2).path("id").asLong());
      assertTrue(batch.path(2).path("orderable").asBoolean());
      JsonNode single = get("/voucher/list/776602").path("data");
      assertEquals(single.path(0), batch.path(0));
      assertEquals(single.path(1), batch.path(1));

      redis.opsForValue().set(stock, "0");
      assertFalse(get(path).path("data").path(0).path("orderable").asBoolean());
      redis.opsForValue().set(stock, "2");
      jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=910092");
      JsonNode soldOut = get(path).path("data").path(0);
      assertEquals(0, soldOut.path("stock").asInt());
      assertFalse(soldOut.path("orderable").asBoolean());
    } finally {
      redis.delete(List.of(stock, activity));
      jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=910092");
      jdbc.update("DELETE FROM tb_voucher WHERE id BETWEEN 910091 AND 910094");
      cache.invalidate("cache:voucher-list:776602");
      cache.invalidate("cache:voucher-meta:910092");
      cache.invalidate("cache:voucher-meta:910094");
    }
  }

  private JsonNode get(String path) {
    return http.get()
        .uri(path)
        .exchange()
        .expectStatus()
        .isOk()
        .returnResult(JsonNode.class)
        .getResponseBody();
  }
}
