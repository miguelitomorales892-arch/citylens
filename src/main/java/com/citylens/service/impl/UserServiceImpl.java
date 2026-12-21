package com.citylens.service.impl;

import static com.citylens.utils.RedisConstants.LOGIN_CODE_KEY;
import static com.citylens.utils.RedisConstants.LOGIN_CODE_TTL;
import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static com.citylens.utils.RedisConstants.LOGIN_USER_TTL;
import static com.citylens.utils.RedisConstants.USER_SIGN_KEY;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.lang.UUID;
import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.auth.EmailChallenge;
import com.citylens.auth.SmsVerificationSender;
import com.citylens.dto.EmailRequest;
import com.citylens.dto.LoginFormDTO;
import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.User;
import com.citylens.mapper.EmailMapper;
import com.citylens.mapper.UserMapper;
import com.citylens.reliability.RateLimiter;
import com.citylens.reliability.RedisScripts;
import com.citylens.service.IUserService;
import com.citylens.utils.RegexUtils;
import com.citylens.utils.SystemConstants;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpSession;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
// Boot 4 使用 jakarta.annotation.Resource 注入 StringRedisTemplate，保留原有按名称优先的装配规则。
// Spring MVC 7 传入 Jakarta HttpSession，控制器、接口和实现的参数类型必须一致。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

  @Resource
  private EmailMapper emails;

  @Resource
  private EmailChallenge challenges;

  @Resource
  private ObjectProvider<SmsVerificationSender> sms;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private RateLimiter rateLimiter;

  private static final DefaultRedisScript<Long> CONSUME_CODE =
      RedisScripts.number("consume-code.lua");

  @Override
  public Result sendCode(String phone, HttpSession session) {
    // 1.校验手机号
    if (RegexUtils.isPhoneInvalid(phone)) {
      // 2.如果不符合，返回错误信息
      return Result.fail("手机号格式错误！");
    }
    if (!rateLimiter.allow("code-phone:" + phone, 1, 60000)) {
      return Result.fail("请一分钟后再获取验证码");
    }
    // 3.符合，生成验证码
    String code = RandomUtil.randomNumbers(6);

    // 手机登录采用独立的 Redis 键和两分钟有效期，邮箱绑定和登录另用独立的键。
    stringRedisTemplate
        .opsForValue()
        .set(LOGIN_CODE_KEY + phone, code, LOGIN_CODE_TTL, TimeUnit.MINUTES);

    // 未接短信时仅在本地 Redis 中演示，不能把验证码写进日志或返回给请求者。
    sms.ifAvailable(channel -> channel.send(phone, code));
    // 返回ok
    return Result.ok();
  }

  @Override
  public Result login(LoginFormDTO loginForm, HttpSession session) {
    // 1.校验手机号
    String phone = loginForm.getPhone();
    if (RegexUtils.isPhoneInvalid(phone)) {
      // 2.如果不符合，返回错误信息
      return Result.fail("手机号格式错误！");
    }
    if (!rateLimiter.allow("login-phone:" + phone, 5, 120000)) {
      return Result.fail("尝试次数过多，请稍后重试");
    }
    String code = loginForm.getCode();
    if (code == null
        || !code.matches("[0-9]{6}")
        || !Long.valueOf(1)
            .equals(
                stringRedisTemplate.execute(
                    CONSUME_CODE, Collections.singletonList(LOGIN_CODE_KEY + phone), code))) {
      return Result.fail("验证码错误或已使用");
    }

    // 4.一致，根据手机号查询用户 select * from tb_user where phone = ?
    User user = query().eq("phone", phone).one();

    // 5.判断用户是否存在
    if (user == null) {
      // 6.不存在，创建新用户并保存
      try {
        user = createUserWithPhone(phone);
      } catch (DuplicateKeyException duplicate) {
        user = query().eq("phone", phone).one();
      }
    }

    return issueToken(user);
  }

  @Override
  public Result<Boolean> emailBound() {
    return Result.ok(emails.bound(UserHolder.getUser().getId()));
  }

  @Override
  public Result<?> sendEmailCode(EmailRequest request) {
    String email = EmailChallenge.normalize(request.email());
    boolean binding = "BIND".equals(request.purpose());
    if (email == null || (!binding && !"LOGIN".equals(request.purpose()))) {
      return Result.fail("请检查邮箱格式和验证码用途");
    }
    if (binding && UserHolder.getUser() == null) {
      return Result.fail("请先登录后绑定");
    }
    long owner = binding ? UserHolder.getUser().getId() : 0L;
    // 绑定时用户身份从令牌取得。未绑定的邮箱不自动注册账号，也不公开其注册情况。
    if (binding && (emails.bound(owner) || emails.owner(email) != null)) {
      return Result.fail("账号或邮箱已绑定");
    }
    if (!binding && emails.owner(email) == null) {
      // 即使没有注册也使用相同冷却窗口，避免从连续请求是否被限流推断账号状态。
      boolean first =
          Boolean.TRUE.equals(
              stringRedisTemplate
                  .opsForValue()
                  .setIfAbsent("email:cooldown:LOGIN:" + email, "1", 60, TimeUnit.SECONDS));
      return first ? Result.ok() : Result.fail("请一分钟后再获取验证码");
    }
    try {
      return challenges.issue(email, owner) ? Result.ok() : Result.fail("请一分钟后再获取验证码");
    } catch (IllegalStateException unavailable) {
      return Result.fail("邮件发送失败，请稍后再试");
    }
  }

  @Override
  public Result<?> bindEmail(EmailRequest request) {
    long userId = UserHolder.getUser().getId();
    String email = EmailChallenge.normalize(request.email());
    if (email == null || !challenges.consume(email, userId, request.code())) {
      return Result.fail("绑定验证码错误、已过期或已使用");
    }
    try {
      // 发码与提交之间可能已有其他绑定成功，依靠数据库的两条唯一约束做最终裁决。
      emails.bind(userId, email);
      return Result.ok();
    } catch (DuplicateKeyException conflict) {
      return Result.fail("账号或邮箱已绑定");
    }
  }

  @Override
  public Result<?> emailLogin(EmailRequest request) {
    String email = EmailChallenge.normalize(request.email());
    if (email == null || !challenges.consume(email, 0L, request.code())) {
      return Result.fail("登录验证码错误、已过期或已使用");
    }
    Long id = emails.owner(email);
    User account = id == null ? null : getById(id);
    return account == null ? Result.fail("请先用手机号登录并绑定邮箱") : issueToken(account);
  }

  // 手机和邮箱共用同一个令牌签发过程，防止登录方式改变用户 ID、可见字段或令牌有效期。
  private Result<String> issueToken(User user) {
    // 7.1.随机生成token，作为登录令牌
    String token = UUID.randomUUID().toString(true);
    // 7.2.将User对象转为HashMap存储
    UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
    Map<String, Object> userMap =
        BeanUtil.beanToMap(
            userDTO,
            new HashMap<>(),
            CopyOptions.create()
                .setIgnoreNullValue(true)
                .setFieldValueEditor((fieldName, fieldValue) -> fieldValue.toString()));
    // 7.3.存储
    String tokenKey = LOGIN_USER_KEY + token;
    stringRedisTemplate.opsForHash().putAll(tokenKey, userMap);
    // 7.4.设置token有效期
    stringRedisTemplate.expire(tokenKey, LOGIN_USER_TTL, TimeUnit.MINUTES);

    // 8.返回token
    return Result.ok(token);
  }

  @Override
  public Result signInToday() {
    // 1.获取当前登录用户
    Long userId = UserHolder.getUser().getId();
    // 2.获取日期
    LocalDateTime now = LocalDateTime.now();
    // 3.拼接key
    String keySuffix = now.format(DateTimeFormatter.ofPattern(":yyyyMM"));
    String key = USER_SIGN_KEY + userId + keySuffix;
    // 4.获取今天是本月的第几天
    int dayOfMonth = now.getDayOfMonth();
    // 5.写入Redis SETBIT key offset 1
    stringRedisTemplate.opsForValue().setBit(key, dayOfMonth - 1, true);
    return Result.ok();
  }

  /**
   * 统计本月截至今天连续签到的天数，不是本月累计签到次数。
   *
   * <p>从今天对应的最低位开始数连续的 1；今天未签到返回 0，统计不会跨越月份。
   */
  @Override
  public Result queryCurrentMonthConsecutiveSignInDays() {
    // 1.获取当前登录用户
    Long userId = UserHolder.getUser().getId();
    // 2.获取日期
    LocalDateTime now = LocalDateTime.now();
    // 3.拼接key
    String keySuffix = now.format(DateTimeFormatter.ofPattern(":yyyyMM"));
    String key = USER_SIGN_KEY + userId + keySuffix;
    // 4.获取今天是本月的第几天
    int dayOfMonth = now.getDayOfMonth();
    // 5.获取本月截止今天为止的所有的签到记录，返回的是一个十进制的数字 BITFIELD sign:5:202203 GET u14 0
    List<Long> bitmapValues =
        stringRedisTemplate
            .opsForValue()
            .bitField(
                key,
                BitFieldSubCommands.create()
                    .get(BitFieldSubCommands.BitFieldType.unsigned(dayOfMonth))
                    .valueAt(0));
    if (bitmapValues == null || bitmapValues.isEmpty()) {
      // 没有任何签到结果
      return Result.ok(0);
    }
    Long signInBitmap = bitmapValues.get(0);
    if (signInBitmap == null || signInBitmap == 0) {
      return Result.ok(0);
    }
    // 6.循环遍历
    int consecutiveDays = 0;
    while (true) {
      // 6.1.让这个数字与1做与运算，得到数字的最后一个bit位  // 判断这个bit位是否为0
      if ((signInBitmap & 1) == 0) {
        // 如果为0，说明未签到，结束
        break;
      } else {
        // 如果不为0，说明已签到，计数器+1
        consecutiveDays++;
      }
      // 把数字右移一位，抛弃最后一个bit位，继续下一个bit位
      signInBitmap >>>= 1;
    }
    return Result.ok(consecutiveDays);
  }

  private User createUserWithPhone(String phone) {
    // 1.创建用户
    User user = new User();
    user.setPhone(phone);
    user.setNickName(SystemConstants.USER_NICK_NAME_PREFIX + RandomUtil.randomString(10));
    // 2.保存用户
    save(user);
    return user;
  }

  @Override
  public Result logout(String token) {
    if (token == null || token.trim().isEmpty()) {
      return Result.fail("缺少登录令牌");
    }
    stringRedisTemplate.delete(LOGIN_USER_KEY + token);
    UserHolder.removeUser();
    return Result.ok();
  }

  @Override
  public Result queryUserById(Long userId) {
    User user = getById(userId);
    return user == null ? Result.ok() : Result.ok(BeanUtil.copyProperties(user, UserDTO.class));
  }
}
