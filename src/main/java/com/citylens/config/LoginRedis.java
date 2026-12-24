package com.citylens.config;

import com.citylens.reliability.RedisScripts;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.TimeoutOptions;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/** 登录态读取使用两条连接，发码、验证码消费和会话签发另用一条。工厂和模板不注册为 Bean， 避免替换 Boot 给秒杀脚本、限流、缓存和消息任务配置的全局连接。 */
@Component
public final class LoginRedis implements AutoCloseable {
  private static final Duration TIMEOUT = Duration.ofMillis(400);
  private static final int MAX_WRITES = 16;
  private final Semaphore permits = new Semaphore(MAX_WRITES);
  private final LettuceConnectionFactory factory;
  private final LettuceConnectionFactory alternate;
  private final LettuceConnectionFactory writes;
  private final StringRedisTemplate template;
  private final StringRedisTemplate alternateTemplate;
  private final StringRedisTemplate login;
  private final ReentrantLock handshake = new ReentrantLock();
  private volatile boolean connected;

  @Resource
  private MeterRegistry metrics;

  @PostConstruct
  void observeWrites() {
    metrics.gauge("citylens.auth.write.active", permits, p -> MAX_WRITES - p.availablePermits());
  }

  // 已发出的写命令即使客户端超时也可能在 Redis 恢复后抵达。与续期一样，两端使用同一宿主时钟。
  // 截止时间作为最后一个参数附加，原脚本仍使用原来的参数序号。
  private static final String DEADLINE =
      """
      local deadline = tonumber(table.remove(ARGV))
      local clock = redis.call('TIME')
      if clock[1] * 1000 + math.floor(clock[2] / 1000) >= deadline then return -2 end
      """;

  public enum Step {
    IP_LIMIT("rate-limit.lua"),
    PHONE_LIMIT("rate-limit.lua"),
    PHONE_ISSUE("redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2]); return 1"),
    PHONE_VERIFY("consume-code.lua"),
    EMAIL_COOLDOWN("return redis.call('SET', KEYS[1], '1', 'EX', 60, 'NX') and 1 or 0"),
    EMAIL_ISSUE("email-challenge.lua"),
    EMAIL_VERIFY("email-challenge.lua"),
    EMAIL_CANCEL("email-challenge.lua"),
    SESSION(
        """
        if not string.match(ARGV[1], '^[1-9]%d*$') or #ARGV[1] > 9 then return -3 end
        if redis.call('EXISTS', KEYS[1]) == 1 then return -3 end
        redis.call('HSET', KEYS[1], unpack(ARGV, 2))
        return redis.call('EXPIRE', KEYS[1], ARGV[1])
        """);

    private final RedisScript<Long> script;

    Step(String body) {
      String commands =
          body.endsWith(".lua") ? RedisScripts.number(body).getScriptAsString() : body;
      script = RedisScript.of(DEADLINE + commands, Long.class);
    }
  }

  public static final class Unavailable extends RuntimeException {
    final Step step;
    final String reason;
    final long elapsedNanos;

    Unavailable(Step step, String reason, long started) {
      super(step.name() + " " + reason);
      this.step = step;
      this.reason = reason;
      elapsedNanos = System.nanoTime() - started;
    }
  }

  LoginRedis(LettuceConnectionFactory shared) {
    LettuceClientConfiguration source = shared.getClientConfiguration();
    ClientOptions original = source.getClientOptions().orElseGet(ClientOptions::create);
    // 已经断线时直接拒绝。连接恢复后仅接收新命令，不能重放旧请求的续期。
    ClientOptions options =
        original
            .mutate()
            .autoReconnect(true)
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .replayFilter(command -> true)
            .requestQueueSize(256)
            .socketOptions(original.getSocketOptions().mutate().connectTimeout(TIMEOUT).build())
            .timeoutOptions(TimeoutOptions.enabled(TIMEOUT))
            .build();
    var builder =
        LettuceClientConfiguration.builder().clientOptions(options).commandTimeout(TIMEOUT);
    source.getClientResources().ifPresent(builder::clientResources);
    source.getRedisCredentialsProviderFactory().ifPresent(builder::redisCredentialsProviderFactory);
    if (source.isUseSsl()) {
      var ssl = builder.useSsl().verifyPeer(source.getVerifyMode());
      if (source.isStartTls()) {
        ssl.startTls();
      }
    }
    // 沿用原站单机 Redis 的地址、鉴权信息和逻辑库号，共用 Netty 资源。
    var config = builder.build();
    factory = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), config);
    alternate = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), config);
    writes = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), config);
    try {
      factory.afterPropertiesSet();
      alternate.afterPropertiesSet();
      writes.afterPropertiesSet();
      template = new StringRedisTemplate(factory);
      alternateTemplate = new StringRedisTemplate(alternate);
      login = new StringRedisTemplate(writes);
    } catch (RuntimeException failure) {
      close();
      throw failure;
    }
  }

  StringRedisTemplate template() {
    return template;
  }

  StringRedisTemplate alternateTemplate() {
    return alternateTemplate;
  }

  /** 登录入口的一次 Redis 操作。写入结果不明时禁止重试，也不尝试另一条鉴权连接。 */
  public long execute(Step step, List<String> keys, String... args) {
    long started = System.nanoTime();
    String outcome = "failure";
    boolean locked = false;
    // 给发码与会话签发单独留出并发额度。拥塞时不排队，不发出结果不明的写命令。
    boolean admitted = permits.tryAcquire();
    try {
      if (!admitted) {
        outcome = "busy";
        throw new Unavailable(step, outcome, started);
      }
      // 冷连接握手在工厂内串行进行。限制首次进入的等待，避免故障时排成长队。
      if (!connected) {
        locked = handshake.tryLock(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        if (!locked) {
          throw new QueryTimeoutException("login handshake busy");
        }
        // 排队期间其他请求可能已经建连，后续限流和发码不再持有握手锁。
        if (connected) {
          handshake.unlock();
          locked = false;
        }
      }
      String[] params = Arrays.copyOf(args, args.length + 1);
      params[args.length] = Long.toString(System.currentTimeMillis() + TIMEOUT.toMillis());
      Long result = login.execute(step.script, keys, (Object[]) params);
      connected = true;
      if (Long.valueOf(-2).equals(result)) {
        throw new QueryTimeoutException("login command expired");
      }
      if (result == null || result < -1 || (step == Step.SESSION && result != 1)) {
        throw new Unavailable(step, outcome, started);
      }
      outcome = result == 1 ? "success" : "rejected";
      return result;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      outcome = "interrupted";
      throw new Unavailable(step, outcome, started);
    } catch (DataAccessException | IllegalStateException e) {
      outcome = e instanceof QueryTimeoutException ? "timeout" : "failure";
      throw new Unavailable(step, outcome, started);
    } finally {
      if (locked) {
        handshake.unlock();
      }
      if (admitted) {
        permits.release();
      }
      metrics
          .timer(
              "citylens.login.redis",
              "stage",
              step.name().toLowerCase(Locale.ROOT),
              "outcome",
              outcome)
          .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }
  }

  @Override
  @PreDestroy
  public void close() {
    try {
      try {
        alternate.destroy();
      } finally {
        writes.destroy();
      }
    } finally {
      factory.destroy();
    }
  }
}
