package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.ISandboxPaymentService;
import com.citylens.utils.UserHolder;
import java.util.HashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 支付金额由后端读取。浏览器不提交收款人、支付状态和订单归属。 */
@RestController
@RequestMapping("/voucher-order")
@RequiredArgsConstructor
public class SandboxPaymentController {
  private final ISandboxPaymentService payments;

  @GetMapping("/pay/sandbox/enabled")
  public Result<Boolean> enabled() {
    return Result.ok(payments.enabled());
  }

  @PostMapping("/{id}/pay/sandbox")
  public Result<?> start(@PathVariable("id") long id) {
    return payments.start(id, UserHolder.getUser().getId());
  }

  @PostMapping("/{id}/pay/sandbox/query")
  public Result<?> query(@PathVariable("id") long id) {
    return payments.query(id, UserHolder.getUser().getId());
  }

  // 支付宝通知使用原表单。拒绝有重复参数的请求，防止验签和入账读取到不同的金额。
  @PostMapping(
      value = "/pay/sandbox/notify",
      consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
      produces = MediaType.TEXT_PLAIN_VALUE)
  public String callback(@RequestParam MultiValueMap<String, String> form) {
    Map<String, String> unique = new HashMap<>();
    for (var entry : form.entrySet()) {
      if (entry.getValue().size() != 1) {
        return "failure";
      }
      unique.put(entry.getKey(), entry.getValue().getFirst());
    }
    return payments.notifyPayment(unique);
  }
}
