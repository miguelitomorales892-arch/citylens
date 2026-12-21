package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IOrderRefundService;
import com.citylens.service.IVoucherRedemptionService;
import com.citylens.utils.UserHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 持券人申请退款或出示凭证，核销必须另由获得门店授权的登录用户操作。 */
@RestController
@RequestMapping("/voucher-order")
@RequiredArgsConstructor
public class VoucherUseController {
  private final IOrderRefundService refunds;
  private final IVoucherRedemptionService redemption;

  @PostMapping("{id}/refund")
  public Result<?> refund(@PathVariable("id") long id) {
    return refunds.refund(id, UserHolder.getUser().getId());
  }

  // 临时凭证相当于出示实体券，禁止浏览器和中间代理缓存响应。
  @PostMapping("{id}/credential")
  public ResponseEntity<Result<String>> credential(@PathVariable("id") long id) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(redemption.issue(id, UserHolder.getUser().getId()));
  }

  public record Verification(long shopId, String token) {}

  // 凭证放入请求体，避免出现在访问日志的 URL 中。门店编号只用于定位，不能代替操作员授权。
  @PostMapping("redeem")
  public Result<?> redeem(@RequestBody Verification body) {
    return redemption.redeem(body.shopId(), UserHolder.getUser().getId(), body.token());
  }
}
