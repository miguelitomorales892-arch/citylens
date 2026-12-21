package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IConsistencyService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 沿用 /ops 管理员校验，浏览器刷新只读页面不会触发修复。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/ops/consistency")
public class ConsistencyController {
  private final IConsistencyService checks;

  @GetMapping
  public Result<?> inspect(
      @RequestParam String kind,
      @RequestParam(defaultValue = "0") long after,
      @RequestParam(defaultValue = "50") int limit) {
    return checks.scan(kind, after, limit, false);
  }

  @PostMapping
  public Result<?> repair(
      @RequestParam String kind,
      @RequestParam(defaultValue = "0") long after,
      @RequestParam(defaultValue = "50") int limit) {
    return checks.scan(kind, after, limit, true);
  }
}
