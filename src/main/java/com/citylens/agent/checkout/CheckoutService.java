package com.citylens.agent.checkout;

import com.citylens.agent.checkout.CheckoutInput.Keys;
import com.citylens.agent.checkout.CheckoutInput.Selection;
import com.citylens.agent.checkout.CheckoutMapper.Saved;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.orchestration.ShopConversation;
import com.citylens.agent.session.TurnStore;
import com.citylens.agent.session.TurnStore.Login;
import com.citylens.agent.tools.VoucherRules;
import com.citylens.agent.tools.VoucherTools;
import com.citylens.agent.tools.VoucherTools.Offer;
import com.citylens.entity.Voucher;
import com.citylens.entity.VoucherOrder;
import com.citylens.enums.OrderStatus;
import com.citylens.mapper.VoucherOrderMapper;
import com.citylens.service.IAgentCheckoutService;
import com.citylens.service.IVoucherOrderService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.redisson.api.RedissonClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅响应本人确认卡。对话、模型、SSE 和索引任务均不持有该服务。 */
@Service
@MapperScan(basePackageClasses = CheckoutMapper.class, annotationClass = Mapper.class)
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public class CheckoutService implements IAgentCheckoutService {
  private final CheckoutPolicy policy;
  private final TurnStore turns;
  private final VoucherTools vouchers;
  private final CheckoutMapper drafts;
  private final IVoucherOrderService orders;
  private final VoucherOrderMapper slots;
  private final RedissonClient locks;
  private final TransactionTemplate tx;
  // 进程替换即撤销未提交的旧凭据。已关联的订单不依赖本次启动的代次。
  private final String generation = random();

  public CheckoutService(
      CheckoutPolicy policy,
      TurnStore turns,
      VoucherTools vouchers,
      CheckoutMapper drafts,
      IVoucherOrderService orders,
      VoucherOrderMapper slots,
      RedissonClient locks,
      TransactionTemplate transactions) {
    this.policy = policy;
    this.turns = turns;
    this.vouchers = vouchers;
    this.drafts = drafts;
    this.orders = orders;
    this.slots = slots;
    this.locks = locks;
    tx = new TransactionTemplate(transactions.getTransactionManager());
    tx.setTimeout(4);
  }

  private static String random() {
    return UUID.randomUUID().toString().replace("-", "");
  }

  private static String digest(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static boolean matches(String hash, String value) {
    return hash != null
        && value != null
        && MessageDigest.isEqual(
            hash.getBytes(StandardCharsets.US_ASCII),
            digest(value).getBytes(StandardCharsets.US_ASCII));
  }

  private static void require(boolean ok, int status) {
    if (!ok) {
      throw new TurnFailure(status);
    }
  }

  private Offer quote(Login user, Selection selection) {
    var receipt = turns.lookup(user, selection.clientTurnId());
    require(
        selection.sessionId().equals(receipt.sessionId())
            && selection.version() == receipt.version(),
        409);
    var batch = vouchers.batch(user.user(), List.of(selection.shopId()), null, false);
    var offers = batch.byShop().get(selection.shopId());
    require(
        !batch.incomplete()
            && offers != null
            && ShopConversation.showed(
                receipt, selection.listVersion(), Long.toString(selection.shopId()), offers),
        409);
    return offers.stream()
        .filter(
            o ->
                Long.toString(selection.voucherId()).equals(o.id())
                    && Long.toString(selection.shopId()).equals(o.shopId())
                    && "ordinary".equals(o.kind())
                    && "open".equals(o.admission())
                    && Boolean.TRUE.equals(o.checkoutEnabled())
                    && o.checkoutVersion() != null)
        .findFirst()
        .orElseThrow(() -> new TurnFailure(409));
  }

  @Override
  public Draft draft(Selection input, String login) {
    var user = new Login(login);
    policy.access(user.user(), "draft");
    long buyer = Long.parseLong(user.user());
    long cancellations = drafts.cancellations(buyer, input.voucherId());
    Offer offer = quote(user, input);
    String shop = drafts.name(input.shopId());
    require(shop != null && !shop.isBlank(), 409);
    String key = random();
    String proof = random();
    var saved =
        new Saved(
            random(),
            buyer,
            digest(login),
            digest(key),
            digest(proof),
            generation,
            input.clientTurnId(),
            input.sessionId(),
            input.version(),
            input.listVersion(),
            input.shopId(),
            shop,
            input.voucherId(),
            offer.title(),
            offer.rules(),
            offer.checkoutVersion(),
            offer.payCents(),
            offer.faceCents(),
            cancellations,
            System.currentTimeMillis() + 120000,
            null);
    require(drafts.create(saved) == 1, 503);
    return new Draft(
        saved.id(),
        key,
        proof,
        offer.shopId(),
        shop,
        offer.id(),
        offer.title(),
        offer.subTitle(),
        offer.rules(),
        offer.payCents(),
        offer.faceCents(),
        saved.expires());
  }

  private static Saved bound(Saved saved, Keys keys, String login) {
    require(
        saved != null
            && matches(saved.loginHash(), login)
            && matches(saved.keyHash(), keys.idempotencyKey()),
        404);
    return saved;
  }

  private void active(Saved saved) {
    require(
        generation.equals(saved.generation()) && saved.expires() > System.currentTimeMillis(), 409);
  }

  // 同一张券可能同时打开多份草稿。原站取消或到期关闭后，旧草稿不能再次建单。
  private void checkCancellations(Saved saved) {
    require(drafts.cancellations(saved.user(), saved.voucher()) == saved.cancellations(), 409);
  }

  @Override
  public Outcome result(Keys keys, String login) {
    var user = new Login(login);
    policy.access(user.user(), "result");
    Saved saved = bound(drafts.read(Long.parseLong(user.user()), keys.draftId()), keys, login);
    if (saved.order() != null) {
      return outcome(saved, saved.order(), "replay");
    }
    active(saved);
    checkCancellations(saved);
    return new Outcome("pending", null, null, null, null);
  }

  @Override
  public Outcome confirm(Keys keys, String login) {
    var user = new Login(login);
    policy.access(user.user(), "confirm");
    long buyer = Long.parseLong(user.user());
    Saved before = bound(drafts.read(buyer, keys.draftId()), keys, login);
    if (before.order() != null) {
      return outcome(before, before.order(), "replay");
    }
    require(policy.writable(before.pay()), 403);
    active(before);
    require(matches(before.proofHash(), keys.proof()), 409);
    var lock = locks.getLock("lock:order:ordinary:" + buyer);
    require(lock.tryLock(), 409);
    try {
      return tx.execute(
          status -> {
            slots.insertOrdinarySlot(buyer, before.voucher());
            require(slots.lockOrdinarySlot(buyer, before.voucher()).size() == 1, 409);
            var current = bound(drafts.lock(buyer, keys.draftId()), keys, login);
            if (current.order() != null) {
              return outcome(current, current.order(), "replay");
            }
            require(before.equals(current) && matches(current.proofHash(), keys.proof()), 409);
            active(current);
            checkCancellations(current);
            Offer fresh = quote(user, current.selection());
            require(current.ruleVersion().equals(fresh.checkoutVersion()), 409);
            require(current.shopName().equals(drafts.name(current.shop())), 409);
            var placed =
                orders.placeOrdinaryInSlot(
                    current.voucher(), v -> valid(current, v, Instant.now(), policy.daily()));
            require(placed != null, 409);
            var result =
                outcome(current, placed.orderId(), placed.created() ? "created" : "existing");
            require(
                drafts.complete(
                        current, placed.orderId(), placed.created(), System.currentTimeMillis())
                    == 1,
                409);
            return result;
          });
    } finally {
      lock.unlock();
    }
  }

  static boolean valid(Saved saved, Voucher voucher, Instant now, boolean daily) {
    return saved.expires() > now.toEpochMilli()
        && saved.ruleVersion().equals(VoucherRules.checkoutVersion(voucher, now, daily))
        && Objects.equals(saved.shop(), voucher.getShopId())
        && Objects.equals(saved.voucher(), voucher.getId())
        && Objects.equals(saved.pay(), voucher.getPayValue())
        && Objects.equals(saved.face(), voucher.getActualValue())
        && saved.title().equals(voucher.getTitle())
        && saved.rules().equals(voucher.getRules());
  }

  private Outcome outcome(Saved saved, long id, String kind) {
    VoucherOrder row = orders.getById(id);
    require(
        row != null
            && Objects.equals(saved.user(), row.getUserId())
            && Objects.equals(saved.voucher(), row.getVoucherId())
            && row.getStatus() != null
            && row.getStatus() >= 1
            && row.getStatus() <= 6,
        409);
    if (kind.equals("created")) {
      OrderStatus expected = saved.pay() == 0 ? OrderStatus.PAID : OrderStatus.UNPAID;
      require(
          expected.matches(row.getStatus())
              && Objects.equals(saved.pay(), row.getPayValueSnapshot())
              && Objects.equals(saved.shop(), row.getShopIdSnapshot())
              && saved.rules().equals(row.getRulesSnapshot())
              && saved.title().equals(row.getTitleSnapshot()),
          409);
    }
    return new Outcome(
        kind,
        Long.toString(id),
        row.getStatus(),
        row.getPayValueSnapshot(),
        row.getTitleSnapshot());
  }
}
