package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.citylens.payment.SandboxClient;
import com.citylens.payment.SandboxClient.Trade;
import com.citylens.service.IOrderRefundService;
import com.citylens.service.IPaymentSimulationService;
import com.citylens.service.ISandboxPaymentService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.util.LinkedMultiValueMap;

/**
 * 仅替换支付宝 SDK 边界，订单、支付单、状态变更和业务事件仍然经过真实事务。
 *
 * <p>这里验证服务如何处理渠道返回值。外部沙箱账号、真实验签与回调网络需另行联调。
 */
@AutoConfigureRestTestClient
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citylens.payment.sandbox-enabled=true",
      "citylens.payment.mock-enabled=true",
      "citylens.payment.alipay.app-id=2000010100000001",
      "citylens.payment.alipay.seller-id=1000000000000001",
      "citylens.reliability.scheduling-enabled=false"
    })
class SandboxPaymentIntegrationTest {
  @Autowired private RestTestClient http;
  private static final long OWNER = 35001;
  private static final long CENTS = 1200;
  @Autowired private ISandboxPaymentService sandbox;
  @Autowired private IOrderRefundService refunds;
  @Autowired private IPaymentSimulationService simulation;
  @Autowired private JdbcTemplate jdbc;
  @MockitoBean private SandboxClient client;
  private final List<Long> created = new ArrayList<>();
  private long orderId;

  @BeforeEach
  void prepareOrder() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    orderId = newOrder();
  }

  private long newOrder() {
    // 使用独立的正数大订单号，校验从商户支付单号恢复订单号时不会丢失精度。
    // 到期时间按 MySQL 的时钟生成，避免应用与数据库时区不同导致刚建单就过期。
    long id = ThreadLocalRandom.current().nextLong(7_000_000_000_000_000_000L, Long.MAX_VALUE);
    jdbc.update(
        "INSERT INTO tb_voucher_order"
            + "(id,user_id,voucher_id,status,pay_value_snapshot,voucher_type_snapshot,expire_at)"
            + " VALUES(?,?,950001,1,?,0,TIMESTAMPADD(MINUTE,30,NOW()))",
        id,
        OWNER,
        CENTS);
    created.add(id);
    return id;
  }

  @AfterEach
  void cleanOrders() {
    // 只清理本用例插入成功的订单，跨订单冲突场景的两组流水都要清理。
    for (long id : created) {
      jdbc.update("DELETE FROM tb_business_outbox WHERE aggregate_id=?", id);
      // 仅移除当前测试退款订单产生的通知，不能清空买家其他订单的收件记录。
      jdbc.update("DELETE FROM tb_inbox WHERE kind='REFUND' AND target_id=?", id);
      jdbc.update("DELETE FROM tb_order_refund WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_order_transition WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_channel_payment WHERE order_id=?", id);
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=?", id);
    }
  }

  @Test
  void onlyUniqueFormFieldsMayReachPostingWithoutBrowserCredentials() {
    // 平台回调不带浏览器令牌。用真实 HTTP 校验匿名白名单和表单解析，
    // 重复金额即使两值相同也应拒绝，确保验签和入账不会读到两组不同参数。
    start(orderId);
    when(client.verify(anyMap())).thenReturn(true);
    String url = "/voucher-order/pay/sandbox/notify";
    LinkedMultiValueMap<String, String> form = new LinkedMultiValueMap<>();
    notification(orderId).forEach(form::add);
    form.add("total_amount", "10.50");
    assertEquals(
        "failure",
        http.post()
            .uri(url)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(form)
            .exchange()
            .expectStatus()
            .isOk()
            .returnResult(String.class)
            .getResponseBody());
    assertUnpaid(orderId);
    form.set("total_amount", "12.00");
    assertEquals(
        "success",
        http.post()
            .uri(url)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(form)
            .exchange()
            .expectStatus()
            .isOk()
            .returnResult(String.class)
            .getResponseBody());
    assertPaidOnce(orderId);
  }

  @Test
  void onlyOwnerCanStartOrQueryAndMockCannotBypassSandbox() {
    // 即便误将两个开关都打开，测试用的模拟入口也不能绕开沙箱验签直接入账。
    assertFalse(simulation.run(orderId, OWNER, "SUCCESS").getSuccess());
    assertFalse(sandbox.start(orderId, OWNER + 1).getSuccess());
    assertEquals(0, count("SELECT COUNT(*) FROM tb_channel_payment WHERE order_id=?", orderId));
    start(orderId);
    assertFalse(sandbox.query(orderId, OWNER + 1).getSuccess());
    verify(client, never()).query(anyString());
    assertUnpaid(orderId);
  }

  @Test
  void failedSignatureDoesNotChangeAnyBusinessState() {
    // 其余字段均正确，专门验证验签失败时是否拒绝通知。没有使用任何真实平台密钥。
    start(orderId);
    when(client.verify(anyMap())).thenReturn(false);
    assertEquals("failure", sandbox.notifyPayment(notification(orderId)));
    verify(client).verify(anyMap());
    assertUnpaid(orderId);
  }

  @ParameterizedTest
  @CsvSource({
    "app_id,2000010100000002",
    "seller_id,1000000000000002",
    "out_trade_no,A731528",
    "total_amount,12.01",
    "trade_status,WAIT_BUYER_PAY"
  })
  void verifiedNotificationStillRequiresMatchingBusinessFields(String field, String wrong) {
    // 每次只改一个字段并假设验签通过，确认应用、收款方、支付单、金额与成功状态逐项校验。
    start(orderId);
    when(client.verify(anyMap())).thenReturn(true);
    Map<String, String> params = notification(orderId);
    params.put(field, wrong);
    assertEquals("failure", sandbox.notifyPayment(params));
    assertUnpaid(orderId);
  }

  @Test
  void repeatedNotificationIsIdempotentButConflictingTradeIsRejected() {
    start(orderId);
    when(client.verify(anyMap())).thenReturn(true);
    for (int replay = 0; replay < 10; replay++) {
      assertEquals("success", sandbox.notifyPayment(notification(orderId)));
    }
    // 同一商户单号的另一个渠道流水属于冲突，不能按“已经付款”直接确认成功。
    Map<String, String> conflict = notification(orderId);
    conflict.put("trade_no", "999" + orderId);
    assertEquals("failure", sandbox.notifyPayment(conflict));
    assertPaidOnce(orderId);
  }

  @Test
  void oneTradeCannotCreditTwoDifferentOrders() {
    // 第一次入账已占用渠道流水。第二笔订单即使金额相同，也必须整体回滚，不能多发一张券。
    start(orderId);
    long other = newOrder();
    start(other);
    when(client.verify(anyMap())).thenReturn(true);
    assertEquals("success", sandbox.notifyPayment(notification(orderId)));
    Map<String, String> conflict = notification(other);
    conflict.put("trade_no", "20000101" + orderId);
    assertEquals("failure", sandbox.notifyPayment(conflict));
    assertUnpaid(other);
    assertPaidOnce(orderId);
  }

  @Test
  void activeQueryRepairsMissingCallbackAndLateNotificationDoesNotCreditAgain() {
    start(orderId);
    // 跳过异步通知，模拟回调丢失。查单确认后再送达原通知，两个入口应共用同一套幂等判断。
    String number = "A" + orderId;
    when(client.query(number))
        .thenReturn(new Trade(number, "20000101" + orderId, CENTS, "TRADE_SUCCESS"));
    assertTrue(sandbox.query(orderId, OWNER).getSuccess());
    assertPaidOnce(orderId);
    when(client.verify(anyMap())).thenReturn(true);
    assertEquals("success", sandbox.notifyPayment(notification(orderId)));
    assertPaidOnce(orderId);
  }

  @Test
  void uncertainRefundKeepsTicketFrozenAndReusesSameRequestNumber() {
    start(orderId);
    when(client.verify(anyMap())).thenReturn(true);
    assertEquals("success", sandbox.notifyPayment(notification(orderId)));
    // 首次请求可能在渠道已执行，仅返回超时。核实前不让用户再使用券，重试仍传原单号。
    when(client.refund("A" + orderId, "R" + orderId, CENTS))
        .thenThrow(new IllegalStateException("超时"))
        .thenReturn(true);
    assertFalse(refunds.refund(orderId, OWNER).getSuccess());
    assertEquals(
        5,
        jdbc.queryForObject(
            "SELECT status+0 FROM tb_voucher_order WHERE id=?", Integer.class, orderId));
    assertTrue(refunds.refund(orderId, OWNER).getSuccess());
    assertTrue(refunds.refund(orderId, OWNER).getSuccess());
    verify(client, org.mockito.Mockito.times(2)).refund("A" + orderId, "R" + orderId, CENTS);
  }

  @Test
  void rejectedRefundPreservesHistoryAndRestoresUse() {
    start(orderId);
    when(client.verify(anyMap())).thenReturn(true);
    assertEquals("success", sandbox.notifyPayment(notification(orderId)));
    // 仅明确拒绝才会恢复使用资格，不将网络异常混同为失败。
    when(client.refund("A" + orderId, "R" + orderId, CENTS)).thenReturn(false);
    assertFalse(refunds.refund(orderId, OWNER).getSuccess());
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT status+0 FROM tb_voucher_order WHERE id=?", Integer.class, orderId));
    assertEquals(
        "FAILED",
        jdbc.queryForObject(
            "SELECT state FROM tb_order_refund WHERE order_id=?", String.class, orderId));
  }

  private void start(long id) {
    // 只返回保留测试域名的地址，不打开收银台。校验调用 SDK 时使用后端快照中的 1200 分。
    String number = "A" + id;
    when(client.page(number, CENTS)).thenReturn("https://pay.example.test/" + number);
    assertTrue(sandbox.start(id, OWNER).getSuccess());
    verify(client).page(number, CENTS);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_channel_payment WHERE order_id=? AND channel='ALIPAY'"
                + " AND payment_no=? AND amount_cents=? AND state='PENDING'",
            Integer.class,
            id,
            number,
            CENTS));
    assertUnpaid(id);
  }

  private Map<String, String> notification(long id) {
    // 支付宝通知使用元，订单快照使用分。每次重放新建参数表，避免前一次处理改变后续输入。
    Map<String, String> params = new HashMap<>();
    params.put("app_id", "2000010100000001");
    params.put("seller_id", "1000000000000001");
    params.put("out_trade_no", "A" + id);
    params.put("trade_no", "20000101" + id);
    params.put("total_amount", "12.00");
    params.put("trade_status", "TRADE_SUCCESS");
    params.put("sign_type", "RSA2");
    params.put("sign", "local-test-only");
    return params;
  }

  private void assertUnpaid(long id) {
    assertEquals(1, count("SELECT COUNT(*) FROM tb_voucher_order WHERE id=? AND status=1", id));
    assertEquals(0, count("SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?", id));
    assertEquals(0, count("SELECT COUNT(*) FROM tb_business_outbox WHERE aggregate_id=?", id));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_channel_payment"
                + " WHERE order_id=? AND state='PENDING' AND channel_trade_no IS NULL",
            id));
  }

  private void assertPaidOnce(long id) {
    // 同时检查原始渠道号、业务状态、转换记录和付款事件，覆盖只更新一部分表的错误。
    assertEquals(1, count("SELECT COUNT(*) FROM tb_voucher_order WHERE id=? AND status=2", id));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_channel_payment"
                + " WHERE order_id=? AND state='PAID' AND channel_trade_no=?",
            Integer.class,
            id,
            "20000101" + id));
    assertEquals(1, count("SELECT COUNT(*) FROM tb_order_transition WHERE order_id=?", id));
    assertEquals(
        1,
        count(
            "SELECT COUNT(*) FROM tb_business_outbox WHERE aggregate_id=? AND kind='ORDER_PAID'",
            id));
  }

  private int count(String sql, long id) {
    return jdbc.queryForObject(sql, Integer.class, id);
  }
}
