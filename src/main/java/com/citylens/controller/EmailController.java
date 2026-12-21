package com.citylens.controller;

import com.citylens.dto.EmailRequest;
import com.citylens.dto.Result;
import com.citylens.service.IUserService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 绑定依赖已登录的身份，邮箱登录复用原有令牌，客户端无需切换鉴权方式。 */
@RestController
@RequestMapping("/user/email")
public class EmailController {
  private final IUserService users;

  public EmailController(IUserService users) {
    this.users = users;
  }

  @PostMapping("/code")
  public Result<?> send(@RequestBody EmailRequest request) {
    return users.sendEmailCode(request);
  }

  @PostMapping("/bind")
  public Result<?> bind(@RequestBody EmailRequest request) {
    return users.bindEmail(request);
  }

  @GetMapping("/bound")
  public Result<Boolean> bound() {
    return users.emailBound();
  }

  @PostMapping("/login")
  public Result<?> login(@RequestBody EmailRequest request) {
    return users.emailLogin(request);
  }
}
