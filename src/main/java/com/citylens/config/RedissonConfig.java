package com.citylens.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RedissonConfig {

  // Boot 4 管理 Lettuce，独立创建的 Redisson 需要自己读取同一组单机连接参数。
  // 客户端在应用内共享，关闭 Spring 上下文时统一释放连接和看门狗的调度资源。
  @Bean(destroyMethod = "shutdown")
  public RedissonClient redissonClient(
      @Value("${spring.data.redis.host}") String host,
      @Value("${spring.data.redis.port:6379}") int port,
      @Value("${spring.data.redis.database:0}") int database,
      @Value("${spring.data.redis.password:}") String password) {
    Config config = new Config();
    // 同一台 Redis 的不同逻辑库拥有各自的键空间。若只同步地址和端口，切到 1 号库时，
    // Lettuce 已经换库，锁仍留在 0 号库。未指定库号时两者都沿用默认的 0 号库。
    SingleServerConfig server = config.useSingleServer();
    server.setAddress("redis://" + host + ":" + port).setDatabase(database);
    // 旧版在单机节点上调用 server.setPassword，Redisson 4.9 已将这个入口标为弃用。
    // 认证信息放在客户端级的 Config 上，地址和库号仍属于单机节点。
    // 隔离测试的 Redis 没有设置密码，空串表示无需认证。保留非空密码的原始内容。
    if (!password.isEmpty()) {
      config.setPassword(password);
    }
    return Redisson.create(config);
  }
}
