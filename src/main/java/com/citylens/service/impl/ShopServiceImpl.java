package com.citylens.service.impl;

import static com.citylens.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.citylens.utils.RedisConstants.CACHE_SHOP_TTL;
import static com.citylens.utils.RedisConstants.SHOP_GEO_KEY;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.dto.Result;
import com.citylens.dto.ShopSearchDTO;
import com.citylens.entity.Shop;
import com.citylens.mapper.ShopMapper;
import com.citylens.service.IBehaviorJournalService;
import com.citylens.service.IBusinessOutboxService;
import com.citylens.service.IShopService;
import com.citylens.utils.CacheClient;
import com.citylens.utils.SystemConstants;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
// Boot 4 使用 jakarta.annotation.Resource 注入 IBehaviorJournalService，保留原有按名称优先的装配规则。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {
  @Resource
  private IBehaviorJournalService behavior;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private CacheClient cacheClient;

  @Resource
  private IBusinessOutboxService outbox;

  @Override
  public Result queryById(Long id) {
    // 解决缓存穿透
    Shop shop =
        cacheClient.queryWithPassThrough(
            CACHE_SHOP_KEY, id, Shop.class, this::getById, CACHE_SHOP_TTL, TimeUnit.MINUTES);

    // 互斥锁解决缓存击穿
    // Shop shop = cacheClient
    //         .queryWithMutex(CACHE_SHOP_KEY, id, Shop.class, this::getById, CACHE_SHOP_TTL,
    // TimeUnit.MINUTES);

    // 逻辑过期解决缓存击穿
    // Shop shop = cacheClient
    //         .queryWithLogicalExpire(CACHE_SHOP_KEY, id, Shop.class, this::getById, 20L,
    // TimeUnit.SECONDS);

    // Course cache strategies share the same key. A logical-expiry wrapper cannot
    // be deserialized as a Shop by pass-through; repair malformed/mismatched entries.
    if (shop != null && !id.equals(shop.getId())) {
      cacheClient.invalidate(CACHE_SHOP_KEY + id);
      shop =
          cacheClient.queryWithMutex(
              CACHE_SHOP_KEY, id, Shop.class, this::getById, CACHE_SHOP_TTL, TimeUnit.MINUTES);
    }
    if (shop == null) {
      return Result.fail("店铺不存在！");
    }
    // 7.返回
    return Result.ok(shop);
  }

  @Override
  @Transactional
  public Result update(Shop shop) {
    Long id = shop.getId();
    if (id == null) {
      return Result.fail("店铺id不能为空");
    }
    // 接口允许只传经度或只传新分类。修改前锁定这一行取得原分类，防止两个并发迁店请求
    // 都拿到同一份旧分类，漏掉中间那次变更留下的索引。只改名称时无需额外查位置。
    Shop before = null;
    if (shop.getTypeId() != null || shop.getX() != null || shop.getY() != null) {
      before = lambdaQuery().eq(Shop::getId, id).last("FOR UPDATE").one();
    }
    if (!updateById(shop)) {
      return Result.fail("店铺不存在或未修改");
    }
    if (before != null) {
      // 跨分类迁店会让旧分类多出一家、新分类漏掉一家；同类迁址只需处理一次。
      boolean moved = shop.getTypeId() != null && !shop.getTypeId().equals(before.getTypeId());
      if (moved
          || (shop.getX() != null && !shop.getX().equals(before.getX()))
          || (shop.getY() != null && !shop.getY().equals(before.getY()))) {
        outbox.appendGeoInvalidation(before.getTypeId());
        if (moved) {
          outbox.appendGeoInvalidation(shop.getTypeId());
        }
      }
    }
    // 详情缓存与位置索引各自登记，同一事务提交后才清除，回滚不会误删索引。
    outbox.appendShopCacheInvalidation(id);
    return Result.ok();
  }

  @Override
  public Result queryShopByType(Integer typeId, Integer current, Double x, Double y) {
    // 1.判断是否需要根据坐标查询
    if (x == null || y == null) {
      // 不需要坐标查询，按数据库查询
      Page<Shop> page =
          query()
              .eq("type_id", typeId)
              .page(new Page<>(current, SystemConstants.DEFAULT_PAGE_SIZE));
      // 返回数据
      return Result.ok(page.getRecords());
    }

    // 2.计算分页参数
    int from = (current - 1) * SystemConstants.DEFAULT_PAGE_SIZE;
    int end = current * SystemConstants.DEFAULT_PAGE_SIZE;

    // 3.查询redis、按照距离排序、分页。结果：shopId、distance
    String key = SHOP_GEO_KEY + typeId;
    // 先查询再判断空结果是否由键失效造成，避免检查键存在后、执行 GEOSEARCH 前恰好迁店。
    GeoResults<RedisGeoCommands.GeoLocation<String>> results = null;
    // Redis GEO 只能编码有限纬度。超出范围时直接使用下方数据库球面距离查询，
    // 避免在合法的极区坐标上由 GEOSEARCH 提前报错。
    if (Math.abs(y) <= 85.05112878 && Math.abs(x) <= 180.0) {
      results =
          stringRedisTemplate
              .opsForGeo()
              .search(
                  key,
                  GeoReference.fromCoordinate(x, y),
                  new Distance(5000),
                  RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                      .includeDistance()
                      .sortAscending()
                      .limit(end));
    }
    // 4.解析出id
    if (results == null
        || (results.getContent().isEmpty()
            && !Boolean.TRUE.equals(stringRedisTemplate.hasKey(key)))) {
      // 地理索引尚未全量导入或在提交后被清除时，使用同一分类和分页条件回查数据库。
      ShopSearchDTO criteria = new ShopSearchDTO();
      criteria.setTypeId(typeId.longValue());
      criteria.setX(x);
      criteria.setY(y);
      criteria.setPage(current);
      criteria.setSize(SystemConstants.DEFAULT_PAGE_SIZE);
      criteria.setSort("distance");
      return searchShops(criteria);
    }
    List<GeoResult<RedisGeoCommands.GeoLocation<String>>> list = results.getContent();
    if (list.size() <= from) {
      // 没有下一页了，结束
      return Result.ok(Collections.emptyList());
    }
    // 4.1.截取 from ~ end的部分
    List<Long> ids = new ArrayList<>(list.size());
    Map<String, Distance> distanceMap = new HashMap<>(list.size());
    list.stream()
        .skip(from)
        .forEach(
            result -> {
              // 4.2.获取店铺id
              String shopIdStr = result.getContent().getName();
              ids.add(Long.valueOf(shopIdStr));
              // 4.3.获取距离
              Distance distance = result.getDistance();
              distanceMap.put(shopIdStr, distance);
            });
    // 5.根据id查询Shop
    String idStr = StrUtil.join(",", ids);
    List<Shop> shops = query().in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list();
    for (Shop shop : shops) {
      shop.setDistance(distanceMap.get(shop.getId().toString()).getValue());
    }
    // 6.返回
    return Result.ok(shops);
  }

  @Override
  public Result searchShops(ShopSearchDTO criteria) {
    if (criteria.getTypeId() == null || criteria.getTypeId() <= 0) {
      return Result.fail("typeId 必须是正整数");
    }
    Integer page = criteria.getPage();
    Integer size = criteria.getSize();
    if (page == null || page < 1 || page > 100000 || size == null || size < 1 || size > 20) {
      return Result.fail("page 必须为 1~100000，size 必须为 1~20");
    }
    if (criteria.getMaxPrice() != null && criteria.getMaxPrice() < 0) {
      return Result.fail("maxPrice 不能为负数");
    }
    if (criteria.getMinScore() != null
        && (criteria.getMinScore() < 0 || criteria.getMinScore() > 50)) {
      return Result.fail("minScore 必须为 0~50");
    }
    Double x = criteria.getX();
    Double y = criteria.getY();
    if ((x == null) != (y == null)) {
      return Result.fail("x 和 y 必须一起提供");
    }
    if (x != null
        && (!Double.isFinite(x)
            || !Double.isFinite(y)
            || x < -180
            || x > 180
            || y < -90
            || y > 90)) {
      return Result.fail("坐标超出范围");
    }
    String sort = StrUtil.blankToDefault(criteria.getSort(), "score");
    if (!"score".equals(sort) && !"price".equals(sort) && !"distance".equals(sort)) {
      return Result.fail("sort 只支持 score、price、distance");
    }
    if ("distance".equals(sort) && x == null) {
      return Result.fail("按距离排序需要 x 和 y");
    }

    QueryWrapper<Shop> query = new QueryWrapper<>();
    query.eq("type_id", criteria.getTypeId());
    if (StrUtil.isNotBlank(criteria.getKeyword())) {
      query.like("name", criteria.getKeyword().trim());
    }
    if (StrUtil.isNotBlank(criteria.getArea())) {
      String area = criteria.getArea().trim();
      query.and(q -> q.like("area", area).or().like("address", area));
    }
    if (criteria.getMaxPrice() != null) {
      query.le("avg_price", criteria.getMaxPrice());
    }
    if (criteria.getMinScore() != null) {
      query.ge("score", criteria.getMinScore());
    }
    if (Boolean.TRUE.equals(criteria.getHasVoucher())) {
      query.apply(
          "EXISTS (SELECT 1 FROM tb_voucher v "
              + "LEFT JOIN tb_seckill_voucher sv ON sv.voucher_id = v.id "
              + "WHERE v.shop_id = tb_shop.id AND v.status = 1 "
              + "AND (v.type = 0 OR (v.type = 1 AND sv.stock > 0 "
              + "AND sv.begin_time <= NOW() AND sv.end_time >= NOW())))");
    }

    if (x == null) {
      if ("price".equals(sort)) {
        query.orderByAsc("avg_price").orderByDesc("score").orderByAsc("id");
      } else {
        query.orderByDesc("score").orderByAsc("avg_price").orderByAsc("id");
      }
      Page<Shop> resultPage = page(new Page<>(page, size), query);
      return Result.ok(resultPage.getRecords(), resultPage.getTotal());
    }

    // 先用经纬度范围缩小 MySQL 候选集，再用球面距离精确筛选 5 公里范围。
    final double radiusMeters = 5000.0;
    // 粗筛与下方球面公式使用同一个地球半径。原来按每度 111320 米折算时范围偏小，
    // 约 4998 米的店铺会在计算真实距离前被剔除。边界向外留微小余量，最终仍精确限制 5000 米。
    double angle = radiusMeters / 6371000.0;
    double latDelta = Math.toDegrees(angle) + 1e-9;
    query.between("y", y - latDelta, y + latDelta);
    if (Math.abs(y) + latDelta < 90.0) {
      // 用球面圆的最大经度跨度包住候选点。跨过日期变更线时经度会从 180 跳到 -180，
      // 覆盖极点时所有经度都可能命中。这两种情况仅按纬度粗筛，让球面距离决定是否入选。
      double lonDelta =
          Math.toDegrees(Math.asin(Math.sin(angle) / Math.cos(Math.toRadians(y)))) + 1e-9;
      if (Math.abs(x) + lonDelta < 180.0) {
        query.between("x", x - lonDelta, x + lonDelta);
      }
    }
    String distance =
        "(6371000.0 * 2 * ASIN(SQRT(LEAST(1.0, POW(SIN(RADIANS(y - "
            + y
            + ")/2),2) + COS(RADIANS("
            + y
            + ")) * COS(RADIANS(y)) * POW(SIN(RADIANS(x - "
            + x
            + ")/2),2)))))";
    query.apply(distance + " <= {0}", radiusMeters);
    if ("distance".equals(sort)) {
      query.orderByAsc(distance);
    } else if ("price".equals(sort)) {
      query.orderByAsc("avg_price");
    } else {
      query.orderByDesc("score");
    }
    query.orderByAsc("id");
    Page<Shop> nearbyPage = page(new Page<>(page, size), query);
    for (Shop shop : nearbyPage.getRecords()) {
      shop.setDistance(distanceMeters(x, y, shop.getX(), shop.getY()));
    }
    return Result.ok(nearbyPage.getRecords(), nearbyPage.getTotal());
  }

  private static double distanceMeters(double x1, double y1, double x2, double y2) {
    double lat1 = Math.toRadians(y1);
    double lat2 = Math.toRadians(y2);
    double deltaLat = lat2 - lat1;
    double deltaLon = Math.toRadians(x2 - x1);
    double a =
        Math.pow(Math.sin(deltaLat / 2), 2)
            + Math.cos(lat1) * Math.cos(lat2) * Math.pow(Math.sin(deltaLon / 2), 2);
    return 6371000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }

  @Override
  public Result catalog(String keyword, Long typeId, Integer page, Integer size, String sort) {
    if (page < 1
        || page > 10000
        || size < 1
        || size > 20
        || keyword.length() > 50
        || (typeId != null && typeId <= 0)
        || !("score".equals(sort) || "price".equals(sort))) {
      return Result.fail("店铺查询参数无效");
    }
    QueryWrapper<Shop> query = new QueryWrapper<>();
    query
        .eq(typeId != null, "type_id", typeId)
        .like(StrUtil.isNotBlank(keyword), "name", keyword.trim());
    if ("price".equals(sort)) {
      query.orderByAsc("avg_price");
    } else {
      query.orderByDesc("score");
    }
    query.orderByAsc("id");
    Page<Shop> result = page(new Page<>(page, size), query);
    return Result.ok(result.getRecords(), result.getTotal());
  }

  @Override
  public Result queryShopsByIds(List<Long> ids) {
    if (ids == null
        || ids.isEmpty()
        || ids.size() > 40
        || ids.stream().anyMatch(id -> id == null || id <= 0)) {
      return Result.fail("ids 必须包含 1~40 个正整数");
    }
    List<Long> uniqueIds = ids.stream().distinct().collect(Collectors.toList());
    return Result.ok(listByIds(uniqueIds));
  }

  @Override
  public Result listAreas() {
    List<String> areas =
        list(new QueryWrapper<Shop>().select("DISTINCT area").isNotNull("area").ne("area", ""))
            .stream()
            .map(Shop::getArea)
            .sorted()
            .collect(Collectors.toList());
    return Result.ok(areas);
  }

  @Override
  @Transactional
  public Result saveShop(Shop shop) {
    // 新店也会改变附近商铺列表。让店铺和失效任务一起提交，不能仅写详情表。
    if (!save(shop)) {
      return Result.fail("店铺保存失败");
    }
    outbox.appendGeoInvalidation(shop.getTypeId());
    return Result.ok(shop.getId());
  }

  @Override
  public Result queryShopByName(String name, Integer current) {
    // 根据类型分页查询
    Page<Shop> page =
        query()
            .like(StrUtil.isNotBlank(name), "name", name)
            .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
    // 返回数据
    return Result.ok(page.getRecords());
  }

  @Override
  public Result queryShopDetail(Long id) {
    return queryShopDetail(id, null);
  }

  @Override
  public Result queryShopDetail(Long id, String visitorId) {
    // 统计放在详情读取之后，缓存命中也算一次浏览。店铺不存在或读取失败不产生访问事件。
    Result result = queryById(id);
    if (Boolean.TRUE.equals(result.getSuccess()) && result.getData() != null) {
      if (UserHolder.getUser() == null && visitorId != null) {
        behavior.recordShopVisit(id, null, visitorId);
      } else {
        // 已登录或无浏览器标识的调用沿用原入口，不为后台访问凭空分配一个访客。
        behavior.recordShopVisit(
            id, UserHolder.getUser() == null ? null : UserHolder.getUser().getId());
      }
    }
    return result;
  }
}
