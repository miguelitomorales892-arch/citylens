package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IVisitorStatsService;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 复用管理端授权，仅允许按店铺和日、周窗口查看汇总。 */
@RestController
@RequiredArgsConstructor
public class VisitorStatsController {
  private final IVisitorStatsService stats;

  @GetMapping("/ops/visitors")
  public Result<?> summary(
      @RequestParam long shopId,
      @RequestParam LocalDate end,
      @RequestParam(defaultValue = "1") int days) {
    return stats.summary(shopId, end, days);
  }
}
