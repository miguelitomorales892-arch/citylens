package com.citylens.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.agent.tools.DiscoveryMapper;
import com.citylens.agent.tools.ShopDiscovery;
import com.citylens.agent.tools.ShopDiscovery.Page;
import com.citylens.agent.tools.ShopDiscovery.Query;
import com.citylens.analytics.BehaviorEvent;
import com.citylens.dto.ShopSearchDTO;
import com.citylens.entity.Shop;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IShopService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 仅在专库的回滚事务中比较助手、原搜索与人工边界。 */
@SpringBootTest(
    properties = {
      "citylens.agent.v2.enabled=true",
      "citylens.reliability.scheduling-enabled=false",
      "citylens.analytics.enabled=false",
      "citylens.mq.enabled=false"
    })
@Transactional
class AgentDiscoveryIT {
  @Autowired private ShopDiscovery discovery;
  @Autowired private IShopService shops;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private IBehaviorAggregationService events;
  @Autowired private SqlSessionFactory sql;
  private final long buyer = ThreadLocalRandom.current().nextLong(600000000, 700000000);
  private final String area = "第三阶段" + buyer;

  @BeforeEach
  void isolate() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
    jdbc.update("UPDATE tb_shop SET recommendable=0 WHERE recommendable=1");
  }

  private Shop store(long type, String name, int price, int stars, double meters) {
    Shop shop =
        new Shop()
            .setName(name)
            .setTypeId(type)
            .setAddress("样本街")
            .setArea(area)
            .setImages("")
            .setX(0.0)
            .setY(Math.toDegrees(meters / 6371000.0))
            .setScore(stars)
            .setAvgPrice((long) price)
            .setComments(0)
            .setSold(0);
    assertTrue(shops.save(shop));
    return shop;
  }

  private Query nearby(Long price, int radius, int page, int size) {
    return new Query(
        1L, "火锅", area, price, 45, radius, "distance", 0.0, 0.0, true, false, page, size);
  }

  private static List<Long> ids(Page page) {
    return page.items().stream().map(i -> Long.valueOf(i.id())).toList();
  }

  private List<Long> writes() {
    return List.of(
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_behavior_event", Long.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_behavior_outbox", Long.class),
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_interest_signal", Long.class));
  }

  @Test
  void yuanTenthsAndInclusiveRadiusAreAppliedTogetherWithoutVisits() {
    assertEquals(1L, discovery.typeId("美食"));
    assertNull(discovery.typeId("不存在的分类"));
    Shop a = store(1, "火锅甲", 86, 45, 100);
    Shop b = store(1, "火锅乙", 108, 47, 250);
    Shop c = store(1, "火锅丙", 128, 50, 500);
    store(1, "火锅丁", 50, 44, 40);
    store(1, "火锅戊", 20, 50, 501);
    store(1, "火锅己", 20, 50, 500.01);
    store(5, "火锅咖啡", 25, 50, 20);
    store(1, "面馆", 20, 50, 10);
    List<Long> before = writes();
    assertEquals(List.of(a.getId()), ids(discovery.find(buyer, nearby(100L, 500, 1, 3))));
    assertEquals(
        List.of(a.getId(), b.getId()), ids(discovery.find(buyer, nearby(120L, 500, 1, 3))));
    Page open = discovery.find(buyer, nearby(null, 500, 1, 3));
    assertEquals(List.of(a.getId(), b.getId(), c.getId()), ids(open));
    assertEquals(500, open.items().getLast().distance(), 1e-6);
    assertFalse(open.hasMore());
    assertFalse(open.changed());
    assertEquals(before, writes());
  }

  @Test
  void exactlyFiveHundredMetresFromANonZeroLatitudeDoesNotRoundOutOrPullInNearMisses() {
    Shop edge = store(1, "边界内", 86, 45, 500);
    Shop outside = store(1, "边界外", 86, 45, 500.0001);
    for (Shop s : List.of(edge, outside)) {
      jdbc.update("UPDATE tb_shop SET x=120.0, y=? WHERE id=?", 30.0 + s.getY(), s.getId());
    }
    for (boolean recommend : List.of(true, false)) {
      Query q =
          new Query(1L, null, area, 120L, 45, 500, "distance", 120.0, 30.0, recommend, false, 1, 3);
      Page result = discovery.find(buyer, q);
      assertEquals(List.of(edge.getId()), ids(result));
      assertEquals(500.0, result.items().getFirst().distance());
    }
  }

  @Test
  void qualificationAndBudgetPrecedePaginationEvenBeyondTheOriginalTopFifty() {
    for (int i = 0; i < 52; i++) {
      Shop ineligible = store(1, "火锅高销量", 800, 50, 1);
      jdbc.update("UPDATE tb_shop SET sold=999 WHERE id=?", ineligible.getId());
    }
    Shop off = store(1, "火锅下架", 50, 50, 2);
    jdbc.update("UPDATE tb_shop SET recommendable=0 WHERE id=?", off.getId());
    store(1, "   ", 20, 50, 2);
    store(9999999, "缺少分类", 20, 50, 2);
    Shop invalid = store(1, "坐标越界", 20, 50, 2);
    jdbc.update("UPDATE tb_shop SET x=181 WHERE id=?", invalid.getId());
    Shop a = store(1, "火锅一", 80, 49, 200);
    Shop b = store(1, "火锅二", 80, 49, 200);
    Shop c = store(1, "火锅三", 80, 49, 200);
    Query first =
        new Query(null, null, area, 100L, 45, null, "score", null, null, true, false, 1, 2);
    Query second =
        new Query(null, null, area, 100L, 45, null, "score", null, null, true, false, 2, 2);
    Page selected = discovery.find(buyer, first);
    assertEquals(List.of(a.getId(), b.getId()), ids(selected));
    assertTrue(selected.hasMore());
    assertEquals(selected, discovery.find(buyer, first));
    Page next = discovery.find(buyer, second);
    assertEquals(List.of(c.getId()), ids(next));
    assertFalse(next.hasMore());
    // 定向查找仍沿用原站语义，推荐下架并不禁止本人按店名寻找。
    Page direct =
        discovery.find(
            buyer,
            new Query(1L, "火锅下架", area, null, null, 499, "distance", 0.0, 0.0, false, false, 1, 3));
    assertEquals(List.of(off.getId()), ids(direct));
    Page badPoint =
        discovery.find(
            buyer,
            new Query(1L, "坐标越界", area, null, null, null, null, null, null, false, false, 1, 3));
    assertNull(badPoint.items().getFirst().x());
    assertNull(badPoint.items().getFirst().y());
  }

  @Test
  void sameFiveKilometreOptionsMatchOriginalSearchForEverySort() {
    store(1, "火锅A", 87, 49, 180);
    store(1, "火锅B", 86, 49, 100);
    store(1, "火锅C", 86, 47, 4999);
    store(1, "火锅D", 86, 50, 5001);
    store(1, "火锅E", 130, 50, 10);
    for (String sort : List.of("score", "price", "distance")) {
      ShopSearchDTO criteria = new ShopSearchDTO();
      criteria.setTypeId(1L);
      criteria.setKeyword("火锅");
      criteria.setArea(area);
      criteria.setSort(sort);
      criteria.setMaxPrice(120L);
      criteria.setMinScore(45);
      criteria.setX(0.0);
      criteria.setY(0.0);
      criteria.setSize(3);
      List<?> rows = (List<?>) shops.searchShops(criteria).getData();
      List<Shop> expected = rows.stream().map(Shop.class::cast).toList();
      assertEquals(3, expected.size());
      for (boolean recommend : List.of(false, true)) {
        Page result =
            discovery.find(
                buyer,
                new Query(1L, "火锅", area, 120L, 45, 5000, sort, 0.0, 0.0, recommend, false, 1, 3));
        assertEquals(expected.stream().map(Shop::getId).toList(), ids(result));
        for (int i = 0; i < expected.size(); i++) {
          assertEquals(expected.get(i).getDistance(), result.items().get(i).distance(), 1e-6);
        }
      }
    }
  }

  @Test
  void dateLineAndPoleNeverDiscardNearbyCandidates() {
    Shop west = store(1, "跨界", 60, 45, 0);
    Shop north = store(1, "极点", 70, 45, 0);
    jdbc.update("UPDATE tb_shop SET x=-179.999 WHERE id=?", west.getId());
    jdbc.update("UPDATE tb_shop SET x=150, y=89.999 WHERE id=?", north.getId());
    Query across =
        new Query(1L, null, area, null, null, 300, null, 179.999, 0.0, true, false, 1, 3);
    Query pole = new Query(1L, null, area, null, null, 300, null, -30.0, 89.999, true, false, 1, 3);
    assertEquals(List.of(west.getId()), ids(discovery.find(buyer, across)));
    assertEquals(List.of(north.getId()), ids(discovery.find(buyer, pole)));
  }

  @Test
  void approvedProfileReordersOnlyEligibleShopsWithoutRebuildingOrOverridingDistance() {
    Shop food = store(1, "近处火锅", 80, 49, 10);
    Shop cafe = store(5, "咖啡", 65, 46, 50);
    store(5, "昂贵咖啡", 180, 50, 1);
    long past = System.currentTimeMillis() - Duration.ofDays(8).toMillis();
    events.accept(
        BehaviorEvent.current(
            UUID.randomUUID().toString(),
            cafe.getId(),
            buyer,
            "VISIT",
            past,
            "SHOP",
            cafe.getId(),
            null));
    List<Long> before = writes();
    Query ranked =
        new Query(null, null, area, 100L, 45, null, "default", null, null, true, true, 1, 1);
    Query noGrant =
        new Query(null, null, area, 100L, 45, null, "default", null, null, true, false, 1, 1);
    Query distance =
        new Query(null, null, area, 100L, 45, 500, "distance", 0.0, 0.0, true, true, 1, 1);
    Query hotpot = new Query(1L, "火锅", area, 100L, 45, null, null, null, null, true, true, 1, 1);
    Page personalized = discovery.find(buyer, ranked);
    assertEquals(List.of(cafe.getId()), ids(personalized));
    assertTrue(personalized.personalized());
    assertEquals("常看品类", personalized.items().getFirst().reason());
    for (Query q : List.of(noGrant, distance, hotpot)) {
      Page result = discovery.find(buyer, q);
      assertEquals(List.of(food.getId()), ids(result));
      assertFalse(result.personalized());
    }
    Page cold = discovery.find(buyer + 1, ranked);
    assertEquals(List.of(food.getId()), ids(cold));
    assertFalse(cold.personalized());
    assertNull(cold.items().getFirst().reason());
    Query free = new Query(null, null, null, null, null, null, null, null, null, true, true, 1, 3);
    Query anon = new Query(null, null, null, null, null, null, null, null, null, true, false, 1, 3);
    Page withHistory = discovery.find(buyer, free);
    assertTrue(withHistory.personalized());
    assertEquals("常看品类", withHistory.items().getFirst().reason());
    Page anonymous = discovery.find(buyer, anon);
    assertFalse(anonymous.personalized());
    assertFalse(anonymous.items().stream().anyMatch(i -> "常看品类".equals(i.reason())));
    assertEquals(anonymous, discovery.find(buyer + 1, free));
    assertEquals(before, writes());
  }

  @Test
  void explainUsesTheTypeAndCoordinatesIndexAsAnAvailablePath() {
    Query q = nearby(120L, 500, 1, 3);
    var conf = sql.getConfiguration();
    var mapped = conf.getMappedStatement(DiscoveryMapper.class.getName() + ".filtered");
    // 通过与生产查询相同的参数对象生成真实预编译语句。小专库不强制优化器选择某个索引。
    var params =
        Map.of(
            "q",
            q,
            "bounds",
            new DiscoveryMapper.Bounds(-0.005, 0.005, -0.005, 0.005, 500),
            "order",
            "distance",
            "offset",
            0,
            "preferences",
            List.of());
    var bound = mapped.getBoundSql(params);
    assertFalse(bound.getSql().contains(area));
    PreparedStatementSetter bind =
        statement -> conf.newParameterHandler(mapped, params, bound).setParameters(statement);
    var plan =
        jdbc.query(
            "EXPLAIN " + bound.getSql(),
            bind,
            (rs, i) -> rs.getString("table") + " " + rs.getString("possible_keys"));
    assertTrue(
        plan.stream().anyMatch(s -> s.startsWith("s ") && s.contains("idx_shop_type_coords")),
        plan.toString());
  }
}
