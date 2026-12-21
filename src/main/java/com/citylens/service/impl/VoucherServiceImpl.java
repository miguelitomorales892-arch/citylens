package com.citylens.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.auth.AdminPolicy;
import com.citylens.cache.VoucherCatalog;
import com.citylens.dto.Result;
import com.citylens.entity.SeckillVoucher;
import com.citylens.entity.Voucher;
import com.citylens.mapper.SeckillVoucherMapper;
import com.citylens.mapper.VoucherMapper;
import com.citylens.service.IBusinessOutboxService;
import com.citylens.service.ISeckillVoucherService;
import com.citylens.service.IShopService;
import com.citylens.service.IVoucherService;
import com.citylens.utils.CacheClient;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
// Boot 4 使用 jakarta.annotation.Resource 注入 SeckillVoucherMapper，保留原有按名称优先的装配规则。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher>
    implements IVoucherService {

  @Resource
  private SeckillVoucherMapper seckillVoucherMapper;

  @Resource
  private ISeckillVoucherService seckillVoucherService;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private IBusinessOutboxService outbox;

  @Resource
  private CacheClient cache;

  // 列表标记只是查询瞬间的准入提示，最终资格仍由 seckill.lua 原子判断。
  private static final DefaultRedisScript<List> ORDERABLE = new DefaultRedisScript<>();

  static {
    ORDERABLE.setLocation(new ClassPathResource("seckill-orderable.lua"));
    ORDERABLE.setResultType(List.class);
  }

  private Set<Long> activeAdmissions(List<Long> ids) {
    Set<Long> active = new HashSet<>();
    if (ids.isEmpty()) {
      return active;
    }
    // 固定同一批 ID 的顺序，按位置对应脚本结果。普通券不参与 Redis 准入判断。
    List<String> keys = new ArrayList<>();
    for (Long id : ids) {
      keys.add("seckill:activity:" + id);
      keys.add("seckill:stock:" + id);
    }
    try {
      List<?> flags = stringRedisTemplate.execute(ORDERABLE, keys);
      if (flags != null && flags.size() == ids.size()) {
        for (int i = 0; i < flags.size(); i++) {
          if (Long.valueOf(1L).equals(flags.get(i))) {
            active.add(ids.get(i));
          }
        }
      }
    } catch (DataAccessException unavailable) {
      // 无法核实入口状态时保留券的展示信息，但不能仅凭数据库剩余库存显示可抢。
      log.warn("秒杀入口状态查询失败，本次列表暂不开放秒杀", unavailable);
    }
    return active;
  }

  @Override
  public Result<List<Voucher>> queryVoucherBatch(List<Long> shopIds) {
    if (shopIds == null
        || shopIds.isEmpty()
        || shopIds.size() > 20
        || shopIds.stream().anyMatch(id -> id == null || id <= 0)) {
      return Result.fail("ids 必须包含 1~20 个正整数");
    }
    List<Voucher> vouchers = baseMapper.selectActiveForShops(shopIds.stream().distinct().toList());
    markOrderable(vouchers);
    return Result.ok(vouchers);
  }

  @Override
  public Result queryVoucherOfShop(Long shopId) {
    VoucherCatalog catalog =
        cache.queryWithMutex(
            "cache:voucher-list:",
            shopId,
            VoucherCatalog.class,
            id -> {
              VoucherCatalog value = new VoucherCatalog();
              value.setIds(baseMapper.selectActiveVoucherIds(id));
              return value;
            },
            10L,
            TimeUnit.MINUTES);
    List<Voucher> vouchers = new ArrayList<>();
    if (catalog == null || catalog.getIds() == null || catalog.getIds().isEmpty()) {
      return Result.ok(vouchers);
    }
    // Trading stock and time windows are always read live, in one batch rather than N queries.
    Map<Long, SeckillVoucher> activities = new HashMap<>();
    for (SeckillVoucher activity : seckillVoucherService.listByIds(catalog.getIds())) {
      activities.put(activity.getVoucherId(), activity);
    }
    for (Long id : catalog.getIds()) {
      Voucher voucher =
          cache.queryWithMutex(
              "cache:voucher-meta:", id, Voucher.class, this::getById, 10L, TimeUnit.MINUTES);
      if (voucher == null
          || !Objects.equals(voucher.getStatus(), 1)
          || !Objects.equals(voucher.getShopId(), shopId)) {
        continue;
      }
      SeckillVoucher activity = activities.get(id);
      if (activity != null) {
        voucher.setStock(activity.getStock());
        voucher.setBeginTime(activity.getBeginTime());
        voucher.setEndTime(activity.getEndTime());
      }
      vouchers.add(voucher);
    }
    markOrderable(vouchers);
    return Result.ok(vouchers);
  }

  // 单店页与领券中心共用同一套判断。数据库仍有库存时，Redis 可能已预占完毕或正在恢复。
  private void markOrderable(List<Voucher> vouchers) {
    List<Long> timedIds =
        vouchers.stream()
            .filter(v -> Objects.equals(v.getType(), 1))
            .map(Voucher::getId)
            .toList();
    Set<Long> admissions = activeAdmissions(timedIds);
    LocalDateTime now = LocalDateTime.now();
    for (Voucher voucher : vouchers) {
      boolean active =
          Objects.equals(voucher.getType(), 0)
              || (Objects.equals(voucher.getType(), 1)
                  && admissions.contains(voucher.getId())
                  && voucher.getStock() != null
                  && voucher.getStock() > 0
                  && voucher.getBeginTime() != null
                  && voucher.getEndTime() != null
                  && !now.isBefore(voucher.getBeginTime())
                  && !now.isAfter(voucher.getEndTime()));
      voucher.setOrderable(active);
    }
  }

  @Override
  @Transactional
  public void addSeckillVoucher(Voucher voucher) {
    // 保存优惠券
    save(voucher);
    // 保存秒杀信息
    SeckillVoucher seckillVoucher = new SeckillVoucher();
    seckillVoucher.setVoucherId(voucher.getId());
    seckillVoucher.setStock(voucher.getStock());
    seckillVoucher.setBeginTime(voucher.getBeginTime());
    seckillVoucher.setEndTime(voucher.getEndTime());
    seckillVoucherService.save(seckillVoucher);
    seckillVoucherMapper.insertActivity(voucher.getId(), voucher.getStock());
    outbox.appendBusinessEvent("SECKILL_PUBLISH", voucher.getId(), null);
    // 秒杀发布只负责准入，店铺列表缓存的是券 ID。两项任务随券一起提交，避免依赖 Canal 才能看到新券。
    outbox.appendVoucherListInvalidation(voucher.getShopId());
  }

  @Resource
  private IShopService shopService;

  @Resource
  private AdminPolicy admins;

  private String validate(Voucher v, boolean seckill) {
    if (!admins.currentUserIsAdmin()) {
      return "当前账号没有发券权限";
    }
    if (v.getId() != null
        || v.getShopId() == null
        || v.getShopId() <= 0
        || shopService.getById(v.getShopId()) == null) {
      return "关联店铺不存在或参数无效";
    }
    if (v.getTitle() == null
        || v.getTitle().trim().isEmpty()
        || v.getTitle().length() > 100
        || v.getRules() == null
        || v.getRules().trim().isEmpty()
        || v.getRules().length() > 1000
        || (v.getSubTitle() != null && v.getSubTitle().length() > 200)) {
      return "标题或规则无效";
    }
    if (v.getPayValue() == null
        || v.getActualValue() == null
        || v.getPayValue() < 0
        || v.getActualValue() <= 0
        || v.getActualValue() > 10000000
        || v.getPayValue() > v.getActualValue()) {
      return "券金额无效";
    }
    if (seckill
        && (v.getStock() == null
            || v.getStock() <= 0
            || v.getStock() > 100000
            || v.getBeginTime() == null
            || v.getEndTime() == null
            || !v.getEndTime().isAfter(v.getBeginTime()))) {
      return "秒杀库存或时间无效";
    }
    v.setType(seckill ? 1 : 0);
    v.setStatus(1);
    v.setCreateTime(null);
    v.setUpdateTime(null);
    if (!v.getTitle().startsWith("【演示】")) {
      v.setTitle("【演示】" + v.getTitle().trim());
    }
    return v.getTitle().length() > 100 ? "标题过长" : null;
  }

  @Override
  public Result capabilities() {
    Map<String, Object> data = new HashMap<>();
    data.put("can_create_voucher", admins.currentUserIsAdmin());
    data.put("server_time", LocalDateTime.now().toString());
    data.put("server_zone", ZoneId.systemDefault().toString());
    return Result.ok(data);
  }

  @Override
  @Transactional
  public Result createSeckillVoucher(Voucher voucher) {
    String error = validate(voucher, true);
    if (error != null) {
      return Result.fail(error);
    }
    addSeckillVoucher(voucher);
    return Result.ok(voucher.getId());
  }

  @Override
  @Transactional
  public Result createVoucher(Voucher voucher) {
    String error = validate(voucher, false);
    if (error != null) {
      return Result.fail(error);
    }
    if (!save(voucher)) {
      return Result.fail("保存失败");
    }
    // 空目录也会缓存。新建普通券后按店铺清理旧目录，让下一次查询能读取新 ID。
    outbox.appendVoucherListInvalidation(voucher.getShopId());
    return Result.ok(voucher.getId());
  }
}
