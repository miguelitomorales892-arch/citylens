package com.citylens.service.impl;

import cn.hutool.crypto.digest.DigestUtil;
import com.citylens.dto.Result;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.OrderStatus;
import com.citylens.mapper.VoucherRedemptionMapper;
import com.citylens.service.IActivityService;
import com.citylens.service.IOrderTransitionService;
import com.citylens.service.IVoucherRedemptionService;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 出示凭证不改变订单状态，核销凭证和使用优惠券必须在同一事务内完成。 */
@Service
@RequiredArgsConstructor
public class VoucherRedemptionServiceImpl implements IVoucherRedemptionService {
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
  private static final String REJECTED = "凭证无效、已失效或无权核销";
  private final VoucherRedemptionMapper redemption;
  private final IOrderTransitionService transitions;
  private final IActivityService activity;

  @Override
  @Transactional
  public Result<String> issue(long orderId, long userId) {
    // 先锁订单再操作凭证。这样重新出示、扫码核销和买家退款竞争同一行，避免签发已退券。
    VoucherOrder order = redemption.lockOrder(orderId);
    if (!usable(order) || !Long.valueOf(userId).equals(order.getUserId())) {
      return Result.fail("订单不可出示核销凭证");
    }
    // 32 字节安全随机数编码为 43 个字符，无填充符。凭证不包含可预测的用户、订单或店铺编号。
    // 只有本次响应返回原文，数据库和流水均不能直接还原可扫码的内容。
    byte[] random = new byte[32];
    RANDOM.nextBytes(random);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    String hash = DigestUtil.sha256Hex(token);
    long shopId = order.getShopIdSnapshot();
    int changed =
        redemption.issued(orderId)
            ? redemption.renew(orderId, shopId, hash)
            : redemption.issue(orderId, shopId, hash);
    if (changed != 1) {
      return Result.fail("核销凭证签发失败，请重新确认订单状态");
    }
    return Result.ok(token);
  }

  @Override
  @Transactional
  public Result<?> redeem(long shopId, long operatorId, String token) {
    // 统一拒绝消息，避免越权请求区分某张凭证是否存在、在哪家门店或是否已经被使用。
    if (token == null || !TOKEN.matcher(token).matches()) {
      return Result.fail(REJECTED);
    }
    String hash = DigestUtil.sha256Hex(token);
    Long orderId = redemption.locate(hash);
    if (orderId == null) {
      return Result.fail(REJECTED);
    }
    // 定位订单后才获取排他锁。若退款先提交，此时看到的是退款中或已退款，凭证不能再使用。
    VoucherOrder order = redemption.lockOrder(orderId);
    if (!usable(order)
        || order.getShopIdSnapshot() != shopId
        || redemption.lockOperator(shopId, operatorId) == null) {
      return Result.fail(REJECTED);
    }
    // 此处用当前读重新校验凭证、店铺、到期时间和使用标志，不能沿用加锁前普通查询的结果。
    if (redemption.consume(orderId, shopId, hash, operatorId) != 1) {
      return Result.fail(REJECTED);
    }
    // 订单状态、使用时间和业务流水由统一迁移服务维护。凭证已写入时若迁移失败，
    // 必须抛出异常回滚整个事务，不能返回普通失败结果导致孤立的核销记录被提交。
    if (!transitions.move(
        orderId, OrderStatus.PAID, OrderStatus.USED, "门店核销优惠券", "redeem:" + orderId)) {
      throw new IllegalStateException("核销状态迁移失败");
    }
    // 归属为持券人而非操作店员，按订单编号关联原支付，不能使用一次性凭证当事件号。
    activity.record("USE", shopId, order.getUserId(), orderId, Long.toString(orderId));
    return Result.ok();
  }

  private static boolean usable(VoucherOrder order) {
    // 免费券领取后也为 PAID。付款截止时间、秒杀抢购结束时间不等于已售券的使用期限。
    // 没有可靠店铺快照的历史订单无法安全判断归属，不能凭客户端提交的店铺号核销。
    return order != null
        && OrderStatus.PAID.matches(order.getStatus())
        && order.getShopIdSnapshot() != null
        && order.getShopIdSnapshot() > 0;
  }
}
