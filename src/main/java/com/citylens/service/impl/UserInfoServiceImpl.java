package com.citylens.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.dto.Result;
import com.citylens.entity.UserInfo;
import com.citylens.mapper.UserInfoMapper;
import com.citylens.service.IUserInfoService;
import org.springframework.stereotype.Service;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-24
 */
@Service
public class UserInfoServiceImpl extends ServiceImpl<UserInfoMapper, UserInfo>
    implements IUserInfoService {

  // 作者简介面向其他登录用户。通过独立返回类型限制字段，避免新增的账号资料被自动序列化。
  private record AuthorProfile(Long userId, String city, String introduce) {}

  @Override
  public Result<?> queryUserInfo(Long userId) {
    UserInfo info = getById(userId);
    if (info == null) {
      return Result.ok();
    }
    return Result.ok(new AuthorProfile(info.getUserId(), info.getCity(), info.getIntroduce()));
  }
}
