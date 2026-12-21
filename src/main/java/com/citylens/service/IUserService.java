package com.citylens.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.citylens.dto.EmailRequest;
import com.citylens.dto.LoginFormDTO;
import com.citylens.dto.Result;
import com.citylens.entity.User;
import jakarta.servlet.http.HttpSession;

// MyBatis-Plus 3.5.17 将 IService 移到 spring.service 包，继续复用原有的增删改查契约。
// Spring MVC 7 传入 Jakarta HttpSession，控制器、接口和实现的参数类型必须一致。
/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IUserService extends IService<User> {

  Result sendCode(String phone, HttpSession session);

  Result login(LoginFormDTO loginForm, HttpSession session);

  // 同一账号可以用手机号或已绑定邮箱登录，令牌的后续刷新和注销规则一致。
  Result<?> sendEmailCode(EmailRequest request);

  Result<?> bindEmail(EmailRequest request);

  Result<Boolean> emailBound();

  Result<?> emailLogin(EmailRequest request);

  Result signInToday();

  Result queryCurrentMonthConsecutiveSignInDays();

  Result logout(String token);

  Result queryUserById(Long userId);
}
