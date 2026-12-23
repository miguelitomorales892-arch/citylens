package com.citylens.agent.session;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.TimeoutOptions;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** 授权写入和只读确认分开排队，避免丢失的写回包堵住确认。两个模板均不替换原站 Bean。 */
@Component
@ConditionalOnProperty(name = "citylens.agent.v2.enabled", havingValue = "true")
public final class GrantRedis implements AutoCloseable {
  // 800ms 总预算内为一次写入和一次确认各分配 350ms，剩余给调度和本地开销。
  private static final Duration TIMEOUT = Duration.ofMillis(350);
  private final LettuceConnectionFactory writer;
  private final LettuceConnectionFactory reader;
  private final StringRedisTemplate write;
  private final StringRedisTemplate confirm;

  public GrantRedis(LettuceConnectionFactory shared) {
    var source = shared.getClientConfiguration();
    var original = source.getClientOptions().orElseGet(ClientOptions::create);
    // 断线时拒绝新命令，重连不重放已经发送的请求。
    var options =
        original
            .mutate()
            .autoReconnect(true)
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .replayFilter(command -> true)
            .requestQueueSize(32)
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
    var config = builder.build();
    writer = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), config);
    reader = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), config);
    try {
      writer.afterPropertiesSet();
      reader.afterPropertiesSet();
      write = new StringRedisTemplate(writer);
      confirm = new StringRedisTemplate(reader);
    } catch (RuntimeException failure) {
      close();
      throw failure;
    }
  }

  StringRedisTemplate write() {
    return write;
  }

  StringRedisTemplate confirm() {
    return confirm;
  }

  @Override
  @PreDestroy
  public void close() {
    try {
      reader.destroy();
    } finally {
      writer.destroy();
    }
  }
}
