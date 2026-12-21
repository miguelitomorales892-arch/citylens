package com.citylens.utils;

import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static com.citylens.utils.RedisConstants.LOGIN_USER_TTL;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.citylens.dto.UserDTO;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

// Spring MVC 7 拦截器接收 Jakarta Servlet 请求与响应，继续使用 javax 类型将无法覆盖原回调。
public class RefreshTokenInterceptor implements AsyncHandlerInterceptor {

  private StringRedisTemplate stringRedisTemplate;

  public RefreshTokenInterceptor(StringRedisTemplate stringRedisTemplate) {
    this.stringRedisTemplate = stringRedisTemplate;
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
      throws Exception {
    // SSE 完结时容器会把同一请求异步分派回 MVC。该次分派只负责结束流，
    // 初次请求已经完成鉴权，不应再次刷新登录或在应用关闭时访问已停止的 Redis。
    if (isStreamCompletion(request)) {
      return true;
    }
    // 缺失、过期或无效的令牌均不得沿用工作线程残留的身份。
    UserHolder.removeUser();
    // 1.获取请求头中的token
    String token = request.getHeader("authorization");
    if (StrUtil.isBlank(token)) {
      return true;
    }
    // 2.基于TOKEN获取redis中的用户
    String key = LOGIN_USER_KEY + token;
    Map<Object, Object> userMap = stringRedisTemplate.opsForHash().entries(key);
    // 3.判断用户是否存在
    if (userMap.isEmpty()) {
      return true;
    }
    // 5.将查询到的hash数据转为UserDTO
    UserDTO userDTO = BeanUtil.fillBeanWithMap(userMap, new UserDTO(), false);
    if (userDTO.getId() == null || userDTO.getId() <= 0) {
      return true;
    }
    // 6.存在，保存用户信息到 ThreadLocal
    UserHolder.saveUser(userDTO);
    // 7.刷新token有效期
    stringRedisTemplate.expire(key, LOGIN_USER_TTL, TimeUnit.MINUTES);
    // 8.放行
    return true;
  }

  @Override
  public void afterConcurrentHandlingStarted(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (request.getRequestURI().endsWith("/events")) {
      request.setAttribute(RefreshTokenInterceptor.class.getName(), request.getRequestURI());
    }
    // SSE 开启异步处理时，原请求线程会立即回到线程池，等到 afterCompletion 再清理
    // 已经太晚。此处先清一次，防止同一线程上的下一条匿名请求沿用上一位用户的身份。
    UserHolder.removeUser();
  }

  // 请求标记由容器内部设置，且只允许同一路径的异步返回，外部请求头不能跳过登录。
  public static boolean isStreamCompletion(HttpServletRequest request) {
    return request.getDispatcherType() == DispatcherType.ASYNC
        && request
            .getRequestURI()
            .equals(request.getAttribute(RefreshTokenInterceptor.class.getName()));
  }

  @Override
  public void afterCompletion(
      HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex)
      throws Exception {
    // 移除用户
    UserHolder.removeUser();
  }
}
