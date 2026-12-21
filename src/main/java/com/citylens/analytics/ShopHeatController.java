package com.citylens.analytics;

import com.citylens.dto.Result;
import com.citylens.service.IShopHeatService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// Boot 4 使用 jakarta.annotation.Resource 注入 IShopHeatService，保留原有按名称优先的装配规则。
@RestController
@RequestMapping("/shop/hot-ranking")
public class ShopHeatController {
  @Resource
  private IShopHeatService shopHeatService;

  @GetMapping
  public Result ranking(
      @RequestParam(defaultValue = "60") int windowMinutes,
      @RequestParam(defaultValue = "10") int limit) {
    return shopHeatService.ranking(windowMinutes, limit);
  }
}
