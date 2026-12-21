package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IActivityService;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 管理员可以查看跨店数据。商户访问须另走授权店铺入口，不能直接开放此接口。 */
@RestController
@RequiredArgsConstructor
public class ActivityController {
  private final IActivityService activity;

  @GetMapping("/ops/activity")
  public Result<?> report(
      @RequestParam long shopId, @RequestParam LocalDate from, @RequestParam LocalDate to) {
    return activity.report(shopId, from, to);
  }
}
