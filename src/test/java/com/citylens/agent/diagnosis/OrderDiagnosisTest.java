package com.citylens.agent.diagnosis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.agent.tools.AgentOrderQuota;
import com.citylens.agent.tools.AgentReadTools;
import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.VoucherOrder;
import com.citylens.mapper.ChannelPaymentMapper;
import com.citylens.reliability.RateLimiter;
import com.citylens.service.IInboxService;
import com.citylens.service.IOrderTransitionService;
import com.citylens.service.ISeckillService;
import com.citylens.service.IShopTypeService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.utils.UserHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

class OrderDiagnosisTest {
  private final RateLimiter limits = mock(RateLimiter.class);
  private final AgentOrderQuota quota = mock(AgentOrderQuota.class);
  private final IVoucherOrderService orders = mock(IVoucherOrderService.class);
  private final ISeckillService claims = mock(ISeckillService.class);
  private final IOrderTransitionService transitions = mock(IOrderTransitionService.class);
  private final IInboxService inbox = mock(IInboxService.class);
  private final ChannelPaymentMapper payments = mock(ChannelPaymentMapper.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final ReservationLookup reservations = mock(ReservationLookup.class);
  private final OrderDiagnosis service =
      new OrderDiagnosis(
          new AgentReadTools(
              mock(IShopTypeService.class), orders, limits, quota, new SimpleMeterRegistry()),
          orders,
          claims,
          inbox,
          transitions,
          payments,
          redis,
          reservations);

  @BeforeEach
  void login() {
    var principal = new UserDTO();
    principal.setId(11L);
    UserHolder.saveUser(principal);
    when(limits.allow(anyString(), anyInt(), anyLong())).thenReturn(true);
  }

  @AfterEach
  void logout() {
    UserHolder.removeUser();
  }

  private VoucherOrder order(long id, int status, Long cents) {
    return new VoucherOrder()
        .setId(id)
        .setUserId(11L)
        .setVoucherId(22L)
        .setVoucherTypeSnapshot(0)
        .setStatus(status)
        .setPayValueSnapshot(cents);
  }

  private Map<String, Object> payment() {
    return new HashMap<>(
        Map.of(
            "order_id", 42L,
            "state", "PAID",
            "payment_no", "M42",
            "amount_cents", 8900L,
            "channel", "MOCK",
            "channel_trade_no", "test-M42"));
  }

  private void reservation(String state) {
    when(claims.queryReservationStatus(42L, 11L))
        .thenReturn(
            Result.ok(
                Map.of(
                    "order_id", "42",
                    "voucher_id", "22",
                    "state", state,
                    "version", 1L,
                    "reason", "hidden-internal-database-message")));
  }

  private void history(int status) {
    doReturn(Result.ok(List.of(Map.of("to_status", status, "reason", "hidden-reason"))))
        .when(transitions)
        .history(42L, 11L);
  }

  @Test
  void cannotReadOnBehalfOfAnotherUser() {
    var error = assertThrows(TurnFailure.class, () -> service.diagnose("12", "order", "42"));
    assertEquals(401, error.status());
    verifyNoInteractions(orders, claims, inbox, transitions, payments, redis);
  }

  @Test
  void absentAndForeignOrdersAreIndistinguishableBeforePaymentOrHistory() {
    when(orders.getById(42L)).thenReturn(order(42L, 2, 8900L).setUserId(12L));
    for (String id : List.of("42", "43")) {
      var error = assertThrows(TurnFailure.class, () -> service.diagnose("11", "order", id));
      assertEquals(404, error.status());
    }
    verifyNoInteractions(claims, transitions, payments);
  }

  @Test
  void foreignRequestDoesNotPermitLookingUpAnOrder() {
    when(claims.queryReservationStatus(42L, 11L)).thenReturn(Result.fail("请求不存在"));
    var error = assertThrows(TurnFailure.class, () -> service.diagnose("11", "request", "42"));
    assertEquals(404, error.status());
    verifyNoInteractions(orders, transitions, payments);
  }

  @Test
  void sharedReadBudgetCanStopPaymentLookup() {
    doNothing()
        .doThrow(new TurnFailure(429))
        .when(quota)
        .reserve("11", 1, false);
    when(orders.getById(42L)).thenReturn(order(42L, 2, 8900L));
    history(2);
    var error = assertThrows(TurnFailure.class, () -> service.diagnose("11", "order", "42"));
    assertEquals(429, error.status());
    verify(transitions).history(42L, 11L);
    verifyNoInteractions(payments);
  }

  @ParameterizedTest
  @CsvSource({"PROCESSING,处理中", "FAILED,库存", "REVIEW,核查", "SUCCESS,核对"})
  void separatesRequestFromOrderAndNeverQuotesInternalErrors(String state, String note) {
    reservation(state);
    var answer = service.diagnose("11", "request", "42");
    var row = answer.records().getFirst();
    assertEquals(state, row.admission());
    assertEquals("42", row.progressId());
    assertEquals("SUCCESS".equals(state) ? "UNKNOWN" : "NONE", row.order());
    assertTrue(answer.text().contains(note));
    assertFalse(answer.toString().contains("hidden"));
    verifyNoInteractions(transitions, payments);
  }

  @Test
  void missingHistoryAndPriceDoNotTurnAnOldOrderIntoAFreeVoucher() {
    when(orders.getById(42L)).thenReturn(order(42L, 2, null));
    doReturn(Result.ok(List.of())).when(transitions).history(42L, 11L);
    var row = service.diagnose("11", "order", "42").records().getFirst();
    assertNull(row.amountCents());
    assertTrue(row.payment().contains("缺少订单金额快照"));
    assertTrue(row.history().contains("未查到状态流水"));
    assertFalse(row.payment().contains("免费"));
    verify(orders, never()).queryMyOrder(anyLong());
  }

  @Test
  void freePaidMeansClaimed() {
    when(orders.getById(42L)).thenReturn(order(42L, 2, 0L));
    when(payments.find(42L)).thenReturn(null);
    history(2);
    var row = service.diagnose("11", "order", "42").records().getFirst();
    assertTrue(row.payment().contains("免费券已领取"));
    assertEquals("NONE", row.admission());
    assertNull(row.progressId());
    assertFalse(row.history().contains("hidden"));
  }

  @ParameterizedTest
  @CsvSource({"2,PAID", "3,USED", "5,REFUNDING", "6,REFUNDED"})
  void reconcilesLocalPaymentOnlyAfterCheckingOwnershipAndHistory(int code, String status) {
    when(orders.getById(42L)).thenReturn(order(42L, code, 8900L));
    history(code);
    when(payments.find(42L)).thenReturn(payment());
    var row = service.diagnose("11", "order", "42").records().getFirst();
    assertEquals(status, row.order());
    assertEquals("模拟渠道", row.environment());
    assertTrue(row.payment().contains("已入账"));
    assertFalse(row.toString().contains("test-M42"));
    var sequence = inOrder(orders, transitions, payments);
    sequence.verify(orders).getById(42L);
    sequence.verify(transitions).history(42L, 11L);
    sequence.verify(payments).find(42L);
    verifyNoMoreInteractions(orders, transitions, payments);
  }

  @ParameterizedTest
  @CsvSource({
    "state,REVIEW",
    "state,PENDING",
    "state,LOST",
    "state,DELAY",
    "amount_cents,8901",
    "payment_no,M43",
    "order_id,43",
    "channel_trade_no,test-M99",
    "channel_trade_no,''",
    "channel,UNSUPPORTED"
  })
  void rejectsConflictingOrInsufficientPaymentEvidence(String key, String value) {
    when(orders.getById(42L)).thenReturn(order(42L, 2, 8900L));
    history(2);
    var receipt = payment();
    receipt.put(key, value.matches("[0-9]+") ? Long.valueOf(value) : value);
    when(payments.find(42L)).thenReturn(receipt);
    var answer = service.diagnose("11", "order", "42");
    assertEquals("partial", answer.status());
    var row = answer.records().getFirst();
    assertTrue(row.payment().contains("请勿重复支付"));
    assertFalse(row.payment().contains("已入账"));
  }

  @Test
  void alipayIsOnlySandboxEvidence() {
    var receipt = payment();
    receipt.put("channel", "ALIPAY");
    receipt.put("payment_no", "A42");
    receipt.put("channel_trade_no", "private-trade");
    when(orders.getById(42L)).thenReturn(order(42L, 2, 8900L));
    history(2);
    when(payments.find(42L)).thenReturn(receipt);
    var row = service.diagnose("11", "order", "42").records().getFirst();
    assertEquals("支付宝沙箱", row.environment());
    assertTrue(row.payment().contains("已入账"));
    assertFalse(row.toString().contains("private-trade"));
  }

  @Test
  void candidatesSeparateCancelledAndReissuedSnapshotsWithoutReadingPayment() {
    when(reservations.active(22, 11)).thenReturn(null);
    HashOperations<String, Object, Object> hash = mock(HashOperations.class);
    when(redis.opsForHash()).thenReturn(hash);
    when(orders.list(any(QueryWrapper.class)))
        .thenReturn(List.of(order(43L, 1, 9900L), order(42L, 4, 8900L)));
    var answer = service.diagnose("11", "voucher", "22");
    assertEquals("clarify", answer.status());
    assertTrue(answer.candidates().getFirst().label().contains("99.00"));
    assertTrue(answer.candidates().getLast().label().contains("89.00"));
    assertTrue(answer.records().isEmpty());
    verifyNoInteractions(payments, transitions);
  }

  @Test
  void wrongVoucherInRedisIsNotACandidate() {
    when(reservations.active(22, 11)).thenReturn(null);
    HashOperations<String, Object, Object> hash = mock(HashOperations.class);
    when(redis.opsForHash()).thenReturn(hash);
    when(hash.get("seckill:requests:22", "11")).thenReturn("42");
    when(claims.queryReservationStatus(42L, 11L))
        .thenReturn(Result.ok(Map.of("order_id", "42", "voucher_id", "23", "state", "PROCESSING")));
    var answer = service.diagnose("11", "voucher", "22");
    assertTrue(answer.candidates().isEmpty());
    assertTrue(answer.records().isEmpty());
    verifyNoInteractions(payments, transitions);
  }

  @Test
  void messagesWithUnavailableTargetsAreNotShownOrMarkedRead() {
    when(inbox.page(11L, "FAILED", 0))
        .thenReturn(Result.ok(List.of(Map.of("target_id", 42L, "kind", "FAILED", "available", 0))));
    when(inbox.page(11L, "SECKILL", 0)).thenReturn(Result.ok(List.of()));
    var answer = service.diagnose("11", "recent", "");
    assertEquals("clarify", answer.status());
    assertTrue(answer.candidates().isEmpty());
    verify(inbox, never()).read(anyLong(), anyLong());
    verifyNoInteractions(payments, transitions);
  }
}
