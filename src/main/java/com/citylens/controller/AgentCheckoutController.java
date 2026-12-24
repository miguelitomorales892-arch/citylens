package com.citylens.controller;

import com.citylens.agent.checkout.CheckoutInput;
import com.citylens.agent.dto.TurnFailure;
import com.citylens.dto.Result;
import com.citylens.service.IAgentCheckoutService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
@RequestMapping("/agent/checkout")
public class AgentCheckoutController {
  private static final Pattern JSON =
      Pattern.compile(
          "application/json(?: *; *charset *= *(?:utf-8|\"utf-8\"))?", Pattern.CASE_INSENSITIVE);
  private final IAgentCheckoutService checkout;

  public AgentCheckoutController(IAgentCheckoutService checkout) {
    this.checkout = checkout;
  }

  @PostMapping("/draft")
  public Result<?> draft(HttpServletRequest request) throws IOException {
    return Result.ok(
        checkout.draft(CheckoutInput.selection(body(request)), request.getHeader("Authorization")));
  }

  @PostMapping("/confirm")
  public Result<?> confirm(HttpServletRequest request) throws IOException {
    return Result.ok(
        checkout.confirm(
            CheckoutInput.keys(body(request), true), request.getHeader("Authorization")));
  }

  @PostMapping("/result")
  public Result<?> result(HttpServletRequest request) throws IOException {
    return Result.ok(
        checkout.result(
            CheckoutInput.keys(body(request), false), request.getHeader("Authorization")));
  }

  private static byte[] body(HttpServletRequest request) throws IOException {
    if (Collections.list(request.getHeaders("Authorization")).size() != 1) {
      throw new TurnFailure(401);
    }
    if (request.getQueryString() != null
        || request.getContentType() == null
        || !JSON.matcher(request.getContentType()).matches()
        || Collections.list(request.getHeaders("Content-Type")).size() != 1
        || request.getHeader("Content-Encoding") != null
        || request.getContentLengthLong() > CheckoutInput.MAX_BYTES) {
      throw new TurnFailure(400);
    }
    return request.getInputStream().readNBytes(CheckoutInput.MAX_BYTES + 1);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Result<Void>> failure(Exception exception) {
    int status = exception instanceof TurnFailure failure ? failure.status() : 503;
    String message =
        switch (status) {
          case 400 -> "确认信息格式有误";
          case 401 -> "请先登录";
          case 403, 404 -> "本次操作不可用，请核对账号或使用原页面";
          case 409 -> "订单处理中或确认信息已变化，请先核对我的订单";
          case 429 -> "操作频繁，请稍后查询";
          default -> "暂时无法核实，请先到我的订单查询";
        };
    return ResponseEntity.status(status).body(Result.fail(message));
  }
}
