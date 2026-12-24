package com.citylens.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.dto.Result;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.OrderStatus;
import com.citylens.enums.VoucherType;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.mapper.VoucherOrderMapper;
import com.citylens.service.IOrderLifecycleService;
import com.citylens.service.IOrderTransitionService;
import com.citylens.service.IPaymentSimulationService;
import com.citylens.service.ISeckillService;
import com.citylens.service.ISeckillVoucherService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.IVoucherService;
import com.citylens.utils.RedisIdWorker;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
// Boot 4 使用 jakarta.annotation.Resource 注入 ISeckillVoucherService，保留原有按名称优先的装配规则。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder>
    implements IVoucherOrderService {

  @Value("${citylens.payment.mock-enabled:false}")
  private boolean mockPaymentEnabled;

  // 沙箱配置优先于历史演示开关，防止同一张券既能模拟付款又能走外部渠道。
  @Value("${citylens.payment.sandbox-enabled:false}")
  private boolean sandboxEnabled;

  @Resource
  private ISeckillVoucherService seckillVoucherService;

  @Resource
  private IVoucherService voucherService;

  @Resource
  private RedisIdWorker redisIdWorker;

  @Resource
  private RedissonClient redissonClient;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private TransactionTemplate transactionTemplate;

  @Resource
  private IOrderLifecycleService lifecycle;

  @Resource
  private IOrderTransitionService transitions;

  @Resource
  private ChannelPaymentMapper channelPayments;

  @Resource
  private IPaymentSimulationService simulations;

  private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

  static {
    SECKILL_SCRIPT = new DefaultRedisScript<>();
    SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
    SECKILL_SCRIPT.setResultType(Long.class);
  }

  @Resource
  private ISeckillService coordinator;

  @Override
  public void persistSeckill(VoucherOrder order) {
    createVoucherOrder(order);
  }

  protected void createVoucherOrder(VoucherOrder voucherOrder) {
    Long userId = voucherOrder.getUserId();
    Long voucherId = voucherOrder.getVoucherId();
    RLock lock = redissonClient.getLock("lock:order:" + userId);
    if (!lock.tryLock()) {
      throw new IllegalStateException("订单锁忙，保留消息重试");
    }
    try {
      transactionTemplate.execute(
          status -> {
            if (coordinator != null && !coordinator.lockReservationForFulfillment(voucherOrder)) {
              return null;
            }
            VoucherOrder existing = getById(voucherOrder.getId());
            if (existing != null) {
              if (!userId.equals(existing.getUserId())
                  || !voucherId.equals(existing.getVoucherId())) {
                throw new IllegalStateException("订单号冲突");
              }
              if (coordinator != null) {
                coordinator.markReservationSuccessful(voucherOrder.getId());
              }
              return null;
            }
            if (query().eq("user_id", userId).eq("voucher_id", voucherId).count() > 0) {
              throw new IllegalStateException("资格对应的订单号不一致，保留消息核对");
            }
            boolean deducted =
                seckillVoucherService
                    .update()
                    .setSql("stock = stock - 1")
                    .eq("voucher_id", voucherId)
                    .gt("stock", 0)
                    .update();
            if (!deducted) {
              throw new IllegalStateException("库存不足，保留消息核对");
            }
            Voucher voucher = voucherService.getById(voucherId);
            if (voucher == null) {
              throw new IllegalStateException("商品不存在，保留消息核对");
            }
            snapshot(voucherOrder, voucher);
            OrderStatus initial = initialOrderStatus(voucher);
            voucherOrder.setStatus(initial.getCode());
            if (!save(voucherOrder)) {
              throw new IllegalStateException("订单写入失败，回滚库存");
            }
            // 预占成功还没有订单。只在实际建单后记录首次状态，消息重放命中上方已有订单
            // 分支就直接返回。流水、库存、订单和预约同事务提交，任一步失败都一起回滚。
            transitions.record(
                voucherOrder.getId(),
                null,
                initial,
                initial == OrderStatus.PAID ? "免费秒杀券履约并领取" : "秒杀券履约建单，等待支付",
                "create:" + voucherOrder.getId());
            // 普通券和秒杀券都只在真实建单事务中登记一次创建事件。
            // 受理成功还没有扣数据库库存，不能计作下单。若随后预约更新失败，事件也要一起回滚。
            // 免费券有创建量但没有收款，截止时间更新只匹配待付款订单，不生成虚假的支付量。
            lifecycle.registerOrderCreatedEventAndDeadline(voucherOrder.getId());
            if (coordinator != null) {
              coordinator.markReservationSuccessful(voucherOrder.getId());
            }
            return null;
          });
    } finally {
      lock.unlock();
    }
  }

  @Autowired(required = false)
  private MeterRegistry metrics;

  @Override
  public Result seckillVoucher(Long voucherId) {
    if (voucherId == null || voucherId <= 0) {
      return Result.fail("秒杀券参数无效");
    }
    Long userId = UserHolder.getUser().getId();
    long orderId = redisIdWorker.nextId("order");
    // 1.执行lua脚本
    long started = System.nanoTime();
    Long result;
    try {
      result =
          stringRedisTemplate.execute(
              SECKILL_SCRIPT,
              Arrays.asList(
                  "seckill:stock:" + voucherId,
                  "seckill:order:" + voucherId,
                  "stream.orders",
                  "seckill:activity:" + voucherId,
                  "seckill:requests:" + voucherId,
                  "seckill:request:" + orderId),
              voucherId.toString(),
              userId.toString(),
              String.valueOf(orderId));
    } catch (RuntimeException unavailable) {
      if (metrics != null) {
        metrics.counter("citylens.seckill.admissions", "result", "transport_error").increment();
      }
      return Result.fail("订单服务暂时不可用，请稍后查询订单状态");
    } finally {
      if (metrics != null) {
        metrics
            .timer("citylens.seckill.admission")
            .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
      }
    }
    if (metrics != null) {
      metrics
          .counter("citylens.seckill.admissions", "result", admissionMetricLabel(result))
          .increment();
    }
    if (result == null) {
      return Result.fail("订单服务暂时不可用");
    }
    int admissionCode = result.intValue();
    // 2.判断结果是否为0
    if (admissionCode != 0) {
      // 2.1.不为0 ，代表没有购买资格
      if (admissionCode == 2) {
        Object original =
            stringRedisTemplate
                .opsForHash()
                .get("seckill:requests:" + voucherId, userId.toString());
        if (original != null) {
          return Result.ok(Long.parseLong(original.toString()));
        }
        VoucherOrder existing =
            query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherId)
                .orderByDesc("create_time")
                .last("LIMIT 1")
                .one();
        if (existing != null) {
          return Result.ok(existing.getId());
        }
        return Result.fail("已有抢购资格，请查询处理状态");
      }
      return Result.fail(
          admissionCode == 1 ? "库存不足" : admissionCode == 3 ? "活动尚未就绪、已暂停或不在购买时段" : "活动数据异常，请稍后重试");
    }
    // 3.返回订单id
    return Result.ok(orderId);
  }

  @Override
  public Result orderOrdinaryVoucher(Long voucherId) {
    Long userId = UserHolder.getUser().getId();
    RLock lock = redissonClient.getLock("lock:order:ordinary:" + userId);
    if (!lock.tryLock()) {
      return Result.fail("订单正在处理，请稍后查询");
    }
    try {
      return transactionTemplate.execute(
          tx -> {
            baseMapper.insertOrdinarySlot(userId, voucherId);
            baseMapper.lockOrdinarySlot(userId, voucherId);
            Voucher voucher = voucherService.getById(voucherId);
            if (voucher == null
                || voucher.getStatus() == null
                || voucher.getStatus() != 1
                || voucher.getType() == null
                || !VoucherType.ORDINARY.matches(voucher.getType())) {
              return Result.fail("普通券不存在或已下架");
            }
            Placement placed = writeOrdinary(userId, voucher);
            return placed == null ? Result.fail("创建订单失败") : Result.ok(placed.orderId());
          });
    } finally {
      lock.unlock();
    }
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Placement placeOrdinaryInSlot(Long voucherId, Predicate<Voucher> eligible) {
    Long userId = UserHolder.getUser().getId();
    if (!redissonClient.getLock("lock:order:ordinary:" + userId).isHeldByCurrentThread()
        || baseMapper.lockOrdinarySlot(userId, voucherId).size() != 1) {
      throw new IllegalStateException("普通券事务缺少本人锁或占位行");
    }
    Voucher voucher =
        voucherService.lambdaQuery().eq(Voucher::getId, voucherId).last("FOR UPDATE").one();
    if (voucher == null
        || !Integer.valueOf(1).equals(voucher.getStatus())
        || !VoucherType.ORDINARY.matches(voucher.getType())
        || !eligible.test(voucher)) {
      return null;
    }
    return writeOrdinary(userId, voucher);
  }

  private Placement writeOrdinary(Long userId, Voucher voucher) {
    Long voucherId = voucher.getId();
    VoucherOrder existing =
        query()
            .eq("user_id", userId)
            .eq("voucher_id", voucherId)
            .ne("status", OrderStatus.CANCELLED.getCode())
            .orderByDesc("create_time")
            .last("LIMIT 1")
            .one();
    if (existing != null) {
      return new Placement(existing.getId(), false);
    }
    VoucherOrder order = new VoucherOrder();
    order.setId(redisIdWorker.nextId("order"));
    order.setUserId(userId);
    order.setVoucherId(voucherId);
    snapshot(order, voucher);
    // 免费券直接领取；付费券只创建待支付订单，不能冒充支付成功。
    OrderStatus initial = initialOrderStatus(voucher);
    order.setStatus(initial.getCode());
    if (!save(order)) {
      return null;
    }
    // 创建前没有上一状态，用 null 表达。免费券的 PAID 表示已领取，不补造支付流水。
    // 再次点击返回已有订单时不会走到这里，也不会重复登记创建事件。
    transitions.record(
        order.getId(),
        null,
        initial,
        initial == OrderStatus.PAID ? "免费普通券直接领取" : "普通券建单，等待支付",
        "create:" + order.getId());
    lifecycle.registerOrderCreatedEventAndDeadline(order.getId());
    return new Placement(order.getId(), true);
  }

  @Override
  public Result queryMyOrder(Long orderId) {
    VoucherOrder order = getById(orderId);
    if (order == null || !UserHolder.getUser().getId().equals(order.getUserId())) {
      return Result.fail("订单不存在");
    }
    Map<String, Object> detail = BeanUtil.beanToMap(order);
    Voucher voucher = voucherService.getById(order.getVoucherId());
    if (voucher != null) {
      detail.put(
          "voucherType",
          order.getVoucherTypeSnapshot() == null
              ? voucher.getType()
              : order.getVoucherTypeSnapshot());
      detail.put(
          "payValue",
          order.getPayValueSnapshot() == null
              ? voucher.getPayValue()
              : order.getPayValueSnapshot());
      detail.put("shopId", voucher.getShopId());
      detail.put(
          "voucherTitle",
          order.getTitleSnapshot() == null ? voucher.getTitle() : order.getTitleSnapshot());
    }
    return Result.ok(detail);
  }

  @Override
  public Result queryMyVoucherOrder(Long voucherId) {
    VoucherOrder order =
        query()
            .eq("user_id", UserHolder.getUser().getId())
            .eq("voucher_id", voucherId)
            .orderByDesc("create_time")
            .last("LIMIT 1")
            .one();
    return Result.ok(order);
  }

  @Override
  public Result queryMyOrders(Integer page, boolean heldOnly) {
    if (page == null || page < 1 || page > 10000) {
      return Result.fail("分页参数无效");
    }
    LambdaQueryChainWrapper<VoucherOrder> query =
        lambdaQuery().eq(VoucherOrder::getUserId, UserHolder.getUser().getId());
    if (heldOnly) {
      query.eq(VoucherOrder::getStatus, OrderStatus.PAID.getCode());
    }
    Page<VoucherOrder> result =
        query
            .orderByDesc(VoucherOrder::getCreateTime)
            .orderByDesc(VoucherOrder::getId)
            .page(new Page<>(page, 20));
    Map<Long, Voucher> vouchers =
        result.getRecords().isEmpty()
            ? Collections.emptyMap()
            : voucherService
                .listByIds(
                    result.getRecords().stream()
                        .map(VoucherOrder::getVoucherId)
                        .collect(Collectors.toSet()))
                .stream()
                .collect(Collectors.toMap(Voucher::getId, v -> v));
    // 免费券和旧演示订单没有支付流水，不能仅看“已领取”就显示原路退款按钮。
    List<Long> refundable =
        result.getRecords().isEmpty() || (!sandboxEnabled && !mockPaymentEnabled)
            ? List.of()
            : channelPayments.refundable(
                result.getRecords().stream().map(VoucherOrder::getId).toList(),
                sandboxEnabled ? "ALIPAY" : "MOCK");
    List<Map<String, Object>> items = new ArrayList<>();
    for (VoucherOrder order : result.getRecords()) {
      Voucher voucher = vouchers.get(order.getVoucherId());
      Map<String, Object> item = new HashMap<>();
      item.put("order_id", order.getId().toString());
      item.put("refundable", refundable.contains(order.getId()));
      item.put(
          "mock_enabled",
          mockPaymentEnabled
              && !sandboxEnabled
              && OrderStatus.UNPAID.matches(order.getStatus())
              && order.getPayValueSnapshot() != null
              && order.getPayValueSnapshot() > 0);
      item.put("voucher_id", order.getVoucherId());
      item.put("status", order.getStatus());
      item.put("created_at", order.getCreateTime());
      // 原券下架或移除后仍需展示已购权益，避免有退款资格却因页面缺少原金额而隐藏入口。
      if (voucher == null) {
        item.put("shop_id", order.getShopIdSnapshot());
        item.put("title", order.getTitleSnapshot());
        item.put("pay_cents", order.getPayValueSnapshot());
        item.put("voucher_type", order.getVoucherTypeSnapshot());
        item.put("rules", order.getRulesSnapshot());
      }
      if (voucher != null) {
        item.put(
            "shop_id",
            order.getShopIdSnapshot() == null ? voucher.getShopId() : order.getShopIdSnapshot());
        item.put(
            "title",
            order.getTitleSnapshot() == null ? voucher.getTitle() : order.getTitleSnapshot());
        item.put(
            "pay_cents",
            order.getPayValueSnapshot() == null
                ? voucher.getPayValue()
                : order.getPayValueSnapshot());
        item.put(
            "voucher_type",
            order.getVoucherTypeSnapshot() == null
                ? voucher.getType()
                : order.getVoucherTypeSnapshot());
        item.put(
            "rules",
            order.getRulesSnapshot() == null ? voucher.getRules() : order.getRulesSnapshot());
      }
      items.add(item);
    }
    return Result.ok(items, result.getTotal());
  }

  @Override
  public Result payMockOrder(Long orderId, Long expectedPayCents) {
    if (!mockPaymentEnabled || sandboxEnabled) {
      return Result.fail("本地模拟支付未启用");
    }
    return transactionTemplate.execute(
        tx -> {
          Long userId = UserHolder.getUser().getId();
          VoucherOrder order = getById(orderId);
          if (order == null || !userId.equals(order.getUserId())) {
            return Result.fail("订单不存在");
          }
          // 新订单走统一的模拟渠道。锁内核对页面所示金额、归属和截止时间，
          // 避免只改订单状态却没有可供退款查询的原支付流水。
          if (order.getPayValueSnapshot() != null) {
            Map<String, Object> locked = channelPayments.lockOrder(orderId);
            if (locked == null || ((Number) locked.get("user_id")).longValue() != userId) {
              return Result.fail("订单不存在");
            }
            if (expectedPayCents == null
                || expectedPayCents <= 0
                || !expectedPayCents.equals(locked.get("pay_value_snapshot"))) {
              return Result.fail("支付金额不匹配，请重新查询");
            }
            int status = ((Number) locked.get("status")).intValue();
            if (OrderStatus.PAID.matches(status)) {
              return Result.ok(orderId.toString());
            }
            if (!OrderStatus.UNPAID.matches(status)
                || ((Number) locked.get("due")).intValue() != 0) {
              return Result.fail("订单已过期或不在待支付状态");
            }
            Result<?> result = simulations.run(orderId, userId, "SUCCESS");
            return result.getSuccess() ? Result.ok(orderId.toString()) : result;
          }
          // 兼容历史无金额快照的直接调用，不为它伪造渠道凭据。
          Voucher voucher = voucherService.getById(order.getVoucherId());
          Long payable = voucher == null ? null : voucher.getPayValue();
          if (payable == null || payable <= 0 || !payable.equals(expectedPayCents)) {
            return Result.fail("支付金额不匹配，请重新查询");
          }
          if (OrderStatus.PAID.matches(order.getStatus())) {
            return Result.ok(orderId.toString());
          }
          if (!OrderStatus.UNPAID.matches(order.getStatus())) {
            return Result.fail("订单不是待支付状态");
          }
          boolean changed =
              update()
                  .set("status", OrderStatus.PAID.getCode())
                  .set("pay_time", LocalDateTime.now())
                  .eq("id", orderId)
                  .eq("user_id", userId)
                  .eq("status", OrderStatus.UNPAID.getCode())
                  .apply("(expire_at IS NULL OR expire_at > NOW(3))")
                  .update();
          if (!changed) {
            VoucherOrder latest = getById(orderId);
            if (latest == null
                || !userId.equals(latest.getUserId())
                || !OrderStatus.PAID.matches(latest.getStatus())) {
              return Result.fail("订单状态已变化，请刷新后重试");
            }
          }
          if (changed) {
            // 支付重试可能读到已支付并返回成功。只有条件更新命中的请求才改变了状态，
            // 将流水和支付事件放在同一分支，防止幂等响应被当作第二笔支付。
            transitions.record(
                orderId, OrderStatus.UNPAID, OrderStatus.PAID, "模拟支付成功", "mock:" + orderId);
            lifecycle.registerOrderPaidEvent(orderId, userId);
          }
          return Result.ok(orderId.toString());
        });
  }

  @Override
  public Result cancelUnpaidOrdinaryOrder(Long orderId) {
    return transactionTemplate.execute(
        tx -> {
          Long userId = UserHolder.getUser().getId();
          // 与创建支付和关单使用同一加锁顺序，防止取消时恰好创建一笔新的支付。
          Map<String, Object> locked = channelPayments.lockOrder(orderId);
          if (locked == null || !userId.equals(((Number) locked.get("user_id")).longValue())) {
            return Result.fail("订单不存在");
          }
          Map<String, Object> payment = channelPayments.lock(orderId);
          if (payment != null
              && !"CLOSED".equals(payment.get("state"))
              && !"FAILED".equals(payment.get("state"))) {
            return Result.fail("请先核对支付结果，不能直接取消");
          }
          VoucherOrder order = getById(orderId);
          if (order == null || !userId.equals(order.getUserId())) {
            return Result.fail("订单不存在");
          }
          // 取消资格由下单时的类型和应付金额决定。后续改价不能让付费普通单失去取消资格，
          // 改成普通券也不能让历史秒杀单绕过限制，否则会跳过秒杀的库存与资格处理。
          Integer type = order.getVoucherTypeSnapshot();
          Long payable = order.getPayValueSnapshot();
          if (type == null || payable == null) {
            // 兼容没有完整快照的历史订单，只补缺失字段。券已删除且信息不足时拒绝取消。
            Voucher voucher = voucherService.getById(order.getVoucherId());
            if (voucher != null) {
              type = type == null ? voucher.getType() : type;
              payable = payable == null ? voucher.getPayValue() : payable;
            }
          }
          if (!VoucherType.ORDINARY.matches(type) || payable == null || payable <= 0) {
            return Result.fail("仅支持取消未支付的普通券订单");
          }
          if (OrderStatus.CANCELLED.matches(order.getStatus())) {
            return Result.ok(orderId);
          }
          if (!OrderStatus.UNPAID.matches(order.getStatus())) {
            return Result.fail("订单不是待支付状态");
          }
          boolean changed =
              update()
                  .set("status", OrderStatus.CANCELLED.getCode())
                  .eq("id", orderId)
                  .eq("user_id", userId)
                  .eq("status", OrderStatus.UNPAID.getCode())
                  .update();
          if (changed) {
            // 主动取消与到期关闭都落到 CANCELLED。用不同的业务编号和原因还原实际触发者，
            // 只有赢得待支付状态竞争的请求才写入，原有用户、券类型和状态检查继续生效。
            transitions.record(
                orderId,
                OrderStatus.UNPAID,
                OrderStatus.CANCELLED,
                "用户主动取消未支付的普通券订单",
                "cancel:" + orderId);
            lifecycle.registerOrderClosedEvent(orderId, userId);
          }
          return changed ? Result.ok(orderId) : Result.fail("订单状态已变化，请刷新后重试");
        });
  }

  // 订单表的状态码和创建流水来自同一次判断，避免两条写入路径对免费券含义理解不同。
  private static OrderStatus initialOrderStatus(Voucher voucher) {
    boolean freeVoucher = voucher.getPayValue() != null && voucher.getPayValue() == 0L;
    return freeVoucher ? OrderStatus.PAID : OrderStatus.UNPAID;
  }

  private static String admissionMetricLabel(Long result) {
    if (result == null) {
      return "unavailable";
    }
    if (result == 0) {
      return "accepted";
    }
    if (result == 1) {
      return "sold_out";
    }
    if (result == 2) {
      return "duplicate";
    }
    return result == 3 ? "inactive" : "invalid";
  }

  private static void snapshot(VoucherOrder order, Voucher voucher) {
    order.setShopIdSnapshot(voucher.getShopId());
    order.setPayValueSnapshot(voucher.getPayValue());
    order.setTitleSnapshot(voucher.getTitle());
    order.setRulesSnapshot(voucher.getRules());
    order.setVoucherTypeSnapshot(voucher.getType());
  }
}
