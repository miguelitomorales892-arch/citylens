package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IMerchantService;
import com.citylens.utils.UserHolder;
import jakarta.servlet.http.HttpServletResponse;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 店员使用常规登录令牌。禁止代理缓存经营数据，避免不同店员访问相同地址时串店。 */
@RestController
@RequestMapping("/merchant")
@RequiredArgsConstructor
public class MerchantController {
  private final IMerchantService merchants;

  @GetMapping("shops")
  public Result<?> shops(HttpServletResponse response) {
    response.setHeader("Cache-Control", "private, no-store");
    return merchants.shops(UserHolder.getUser().getId());
  }

  @GetMapping("dashboard")
  public Result<?> dashboard(
      @RequestParam long shopId,
      @RequestParam LocalDate from,
      @RequestParam LocalDate to,
      HttpServletResponse response) {
    response.setHeader("Cache-Control", "private, no-store");
    return merchants.dashboard(UserHolder.getUser().getId(), shopId, from, to);
  }
}
