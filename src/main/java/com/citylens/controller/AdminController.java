package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.utils.UserHolder;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** AccessGuard 在请求进入后台前统一校验登录身份和管理员权限。 */
@RestController
@RequestMapping("/admin")
public class AdminController {
  @GetMapping("/session")
  public Result<?> session() {
    return Result.ok(Map.of("admin", true, "userId", UserHolder.getUser().getId().toString()));
  }
}
