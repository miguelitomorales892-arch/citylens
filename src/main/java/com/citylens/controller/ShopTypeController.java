package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IShopTypeService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// Boot 4 使用 jakarta.annotation.Resource 注入 IShopTypeService，保留原有按名称优先的装配规则。
/**
 * 前端控制器
 *
 * @author 虎哥
 */
@RestController
@RequestMapping("/shop-type")
public class ShopTypeController {
  @Resource
  private IShopTypeService typeService;

  @GetMapping("list")
  public Result queryTypeList() {
    return typeService.queryTypeList();
  }
}
