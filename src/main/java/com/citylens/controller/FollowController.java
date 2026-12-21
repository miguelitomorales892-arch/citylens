package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IFollowService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// Boot 4 使用 jakarta.annotation.Resource 注入 IFollowService，保留原有按名称优先的装配规则。
/**
 * 前端控制器
 *
 * @author 虎哥
 */
@RestController
@RequestMapping("/follow")
public class FollowController {

  @Resource
  private IFollowService followService;

  @PutMapping("/{id}/{isFollow}")
  public Result follow(
      @PathVariable("id") Long followUserId, @PathVariable("isFollow") Boolean isFollow) {
    return followService.follow(followUserId, isFollow);
  }

  @GetMapping("/or/not/{id}")
  public Result isFollow(@PathVariable("id") Long followUserId) {
    return followService.isFollow(followUserId);
  }

  @GetMapping("/common/{id}")
  public Result followCommons(@PathVariable("id") Long id) {
    return followService.followCommons(id);
  }
}
