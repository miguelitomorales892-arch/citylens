package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IOrderTransitionService;
import com.citylens.service.IPaymentSimulationService;
import com.citylens.service.IReservationStreamService;
import com.citylens.service.ISeckillService;
import com.citylens.service.IVoucherOrderService;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import java.util.concurrent.RejectedExecutionException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

// Boot 4 使用 jakarta.annotation.Resource 注入 IVoucherOrderService，保留原有按名称优先的装配规则。
/**
 * 前端控制器
 *
 * @author 虎哥
 */
@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {

  @Resource
  private IVoucherOrderService voucherOrderService;

  @Resource
  private ISeckillService coordinator;

  @Resource
  private IReservationStreamService streams;

  @Resource
  private IOrderTransitionService transitions;

  // 只允许本人查看订单流水，身份来自登录令牌，客户端不能指定用户编号。
  @GetMapping("{id}/history")
  public Result<?> history(@PathVariable("id") Long orderId) {
    return transitions.history(orderId, UserHolder.getUser().getId());
  }

  // 后台线程不会继承请求线程的 ThreadLocal。订阅者身份仍由登录拦截器确认，
  // 同时传入原请求头中的令牌供后续复核，不能从 URL 获取用户编号或令牌。
  @GetMapping(value = "requests/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public ResponseEntity<SseEmitter> events(
      @PathVariable("id") Long orderId, @RequestHeader("authorization") String token) {
    SseEmitter emitter;
    try {
      emitter = streams.subscribe(orderId, UserHolder.getUser().getId(), token);
    } catch (RejectedExecutionException busy) {
      // 订阅额度用尽时保留普通查询入口，提示页面稍后重连，避免无限堆积长连接。
      return ResponseEntity.status(503).header("Retry-After", "5").build();
    }
    if (emitter == null) {
      // 他人订单和不存在的订单返回同一个结果，避免利用订阅探测订单是否存在。
      return ResponseEntity.notFound().build();
    }
    // 禁止代理缓存个人状态，通知 Nginx 逐条转发，防止直到流结束才收到第一条消息。
    return ResponseEntity.ok()
        .header("Cache-Control", "no-store")
        .header("X-Accel-Buffering", "no")
        .body(emitter);
  }

  @GetMapping("requests/{id}")
  public Result queryReservationStatus(@PathVariable("id") Long orderId) {
    return coordinator.queryReservationStatus(orderId, UserHolder.getUser().getId());
  }

  @GetMapping("mine")
  public Result myOrders(@RequestParam(defaultValue = "1") Integer page) {
    return voucherOrderService.queryMyOrders(page, false);
  }

  @GetMapping("mine/vouchers")
  public Result myVouchers(@RequestParam(defaultValue = "1") Integer page) {
    return voucherOrderService.queryMyOrders(page, true);
  }

  @PostMapping("seckill/{id}")
  public Result seckillVoucher(@PathVariable("id") Long voucherId) {
    return voucherOrderService.seckillVoucher(voucherId);
  }

  @PostMapping("ordinary/{id}")
  public Result orderOrdinaryVoucher(@PathVariable("id") Long voucherId) {
    return voucherOrderService.orderOrdinaryVoucher(voucherId);
  }

  @PostMapping("{id}/pay/mock")
  public Result payMockOrder(
      @PathVariable("id") Long orderId, @RequestParam Long expectedPayCents) {
    return voucherOrderService.payMockOrder(orderId, expectedPayCents);
  }

  @Resource
  private IPaymentSimulationService simulations;

  // 模拟端点只负责构造异常。身份取自登录上下文，金额和支付单号均由服务端确定。
  @PostMapping("{id}/pay/simulate")
  public Result<?> simulate(
      @PathVariable("id") long id, @RequestParam("scenario") String scenario) {
    return simulations.run(id, UserHolder.getUser().getId(), scenario);
  }

  @GetMapping("{id}")
  public Result queryMyOrder(@PathVariable("id") Long orderId) {
    return voucherOrderService.queryMyOrder(orderId);
  }

  @GetMapping("of/voucher/{id}")
  public Result queryMyVoucherOrder(@PathVariable("id") Long voucherId) {
    return voucherOrderService.queryMyVoucherOrder(voucherId);
  }

  @PostMapping("{id}/cancel")
  public Result cancelUnpaidOrdinaryOrder(@PathVariable("id") Long orderId) {
    return voucherOrderService.cancelUnpaidOrdinaryOrder(orderId);
  }
}
