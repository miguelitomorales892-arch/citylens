package com.citylens.utils;

import static com.citylens.utils.RedisConstants.LOGIN_USER_KEY;
import static com.citylens.utils.RedisConstants.LOGIN_USER_TTL;

import cn.hutool.core.util.StrUtil;
import com.citylens.dto.UserDTO;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

// Spring MVC 7 拦截器接收 Jakarta Servlet 请求与响应，继续使用 javax 类型将无法覆盖原回调。
public class RefreshTokenInterceptor implements AsyncHandlerInterceptor {

  // 每次命令仍限 400 ms。第一次超时后给共享的持久化设备留出恢复窗口。
  private static final long RETRY_DELAY_MS = 350;
  private static final long LATEST_RETRY_MS = 800;
  private static final long REFRESH_BUDGET_MS = LATEST_RETRY_MS + 400;

  // 单机部署的 Java 和 Redis 共用宿主时钟。Redis 暂停时已发送的脚本仍可能在恢复后执行，
  // 因此在服务端检查期限。两次尝试共用绝对到期时间，既不重复延长，也不覆盖并发的新续期。
  // 用户编号按十进制字符串校验，避免 Lua 浮点转换损失长整数精度。
  private static final RedisScript<List> REFRESH =
      RedisScript.of(
          """
          local user = redis.call('HMGET', KEYS[1], 'id', 'nickName', 'icon')
          local id = user[1]
          if not id or #id > 19 or not id:match('^[1-9]%d*$')
              or (#id == 19 and id > '9223372036854775807') then
            return {}
          end
          local clock = redis.call('TIME')
          local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
          if now > tonumber(ARGV[1]) then
            return redis.error_reply('login refresh expired')
          end
          if redis.call('PEXPIRETIME', KEYS[1]) < tonumber(ARGV[2]) then
            if redis.call('PEXPIREAT', KEYS[1], ARGV[2]) ~= 1 then
              return {}
            end
          end
          return user
          """,
          List.class);

  private final Channel primary;
  private final Channel alternate;
  private final AtomicInteger next = new AtomicInteger();

  public RefreshTokenInterceptor(StringRedisTemplate stringRedisTemplate) {
    this(stringRedisTemplate, stringRedisTemplate);
  }

  public RefreshTokenInterceptor(StringRedisTemplate first, StringRedisTemplate second) {
    primary = new Channel(first);
    alternate = first == second ? primary : new Channel(second);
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
    String token = request.getHeader("authorization");
    if (StrUtil.isBlank(token)) {
      return true;
    }
    // 只有服务端确认登录仍有效且续期已完成时才写入线程身份。
    List<?> fields = readSession(LOGIN_USER_KEY + token);
    if (!fields.isEmpty()) {
      UserDTO user = new UserDTO();
      user.setId(Long.valueOf((String) fields.get(0)));
      user.setNickName((String) fields.get(1));
      user.setIcon((String) fields.get(2));
      if (user.getId() > 0) {
        UserHolder.saveUser(user);
      }
    }
    return true;
  }

  private List<?> readSession(String key) throws InterruptedException {
    // 两条连接轮流承接正常请求。Redis 同一连接按顺序回包，超时后不能把唯一一次重读
    // 排在同一条停滞的 TCP 流上。两个请求仍指向同一库，沿用相同截止点和续期时间。
    boolean first = (next.getAndIncrement() & 1) == 0;
    long start = System.currentTimeMillis();
    long started = System.nanoTime();
    String deadline = Long.toString(start + REFRESH_BUDGET_MS);
    String expiry = Long.toString(start + TimeUnit.MINUTES.toMillis(LOGIN_USER_TTL));
    try {
      return (first ? primary : alternate).read(key, deadline, expiry);
    } catch (QueryTimeoutException timeout) {
      // 只重读一次当前会话。断线、类型错误和注销均不重试，业务处理尚未开始。
      // AOF 同步刷盘会同时阻塞两条连接。立即重读会把两次机会耗在同一轮阻塞里。
      // 握手锁已释放。只有首条命令超时才退避，正常请求、业务写入均不等待或重放。
      long latest = TimeUnit.MILLISECONDS.toNanos(LATEST_RETRY_MS);
      long left = latest - (System.nanoTime() - started);
      if (Thread.currentThread().isInterrupted() || left <= 0) {
        throw timeout;
      }
      try {
        TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(RETRY_DELAY_MS), left));
      } catch (InterruptedException cancelled) {
        Thread.currentThread().interrupt();
        throw cancelled;
      }
      if (Thread.currentThread().isInterrupted() || System.nanoTime() - started >= latest) {
        throw timeout;
      }
      return (first ? alternate : primary).read(key, deadline, expiry);
    }
  }

  private static final class Channel {
    private final StringRedisTemplate redis;
    private final ReentrantLock firstRead = new ReentrantLock();
    private volatile boolean connectedOnce;

    Channel(StringRedisTemplate redis) {
      this.redis = redis;
    }

    List<?> read(String key, String deadline, String expiry) throws InterruptedException {
      // 各连接分别限制首次握手等待，不让多个请求在工厂内部串行等待超时。
      if (!connectedOnce) {
        if (!firstRead.tryLock(400, TimeUnit.MILLISECONDS)) {
          throw new RedisConnectionFailureException("登录服务暂不可用");
        }
        try {
          if (!connectedOnce) {
            List<?> result = redis.execute(REFRESH, List.of(key), deadline, expiry);
            connectedOnce = true;
            return result;
          }
        } finally {
          firstRead.unlock();
        }
      }
      return redis.execute(REFRESH, List.of(key), deadline, expiry);
    }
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
