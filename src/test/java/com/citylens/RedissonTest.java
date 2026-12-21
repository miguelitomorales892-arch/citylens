package com.citylens;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.annotation.Resource;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

// 刻意选择隔离 Redis 的 1 号库。两个客户端都默认使用 0 号库时，即使锁客户端漏读
// spring.data.redis.database，测试也能通过。这里由 Lettuce 直接观察 Redisson 的锁键。
@SpringBootTest(properties = "spring.data.redis.database=1")
class RedissonTest {

  // Spring 7 按 Jakarta 规范识别 @Resource。若仍引用旧的 javax 注解，
  // 可重入锁测试的 Redisson 客户端可能没有注入，运行时会遇到空指针。
  @Resource
  private RedissonClient redissonClient;

  @Resource
  private StringRedisTemplate redis;

  private RLock lock;

  @BeforeEach
  void setUp() {
    // 每个用例独占一个键，避免复用旧示例中的固定名称，误把其他用例持有的锁当成竞争结果。
    lock = redissonClient.getLock("test:lock:" + UUID.randomUUID());
  }

  @Test
  void nestedCallsReleaseOnlyTheirOwnHold() throws InterruptedException {
    // 这里的 1 秒是等锁上限。原示例只打日志就返回，拿锁失败也会显示测试成功。
    // 每次成功获取都配对一个 finally，内层释放后，外层仍然有权执行临界区代码。
    assertTrue(lock.tryLock(1L, TimeUnit.SECONDS));
    try {
      assertEquals(1, lock.getHoldCount());
      nestedCall();
      assertEquals(1, lock.getHoldCount());
    } finally {
      lock.unlock();
    }
    assertEquals(0, lock.getHoldCount());
    assertFalse(lock.isLocked());
  }

  private void nestedCall() {
    assertTrue(lock.tryLock());
    try {
      assertEquals(2, lock.getHoldCount());
    } finally {
      lock.unlock();
    }
  }

  @Test
  void anotherThreadCanEnterOnlyAfterUnlock() throws Exception {
    // 同一线程再次 tryLock 会重入。让另一个线程在释放前后各抢一次，
    // 用 Future 等待明确结果，避免依赖 sleep 猜测两个线程的执行顺序。
    try (ExecutorService contender = Executors.newSingleThreadExecutor()) {
      assertTrue(lock.tryLock());
      try {
        assertFalse(contender.submit(this::tryOnce).get(5, TimeUnit.SECONDS));
      } finally {
        lock.unlock();
      }
      assertTrue(contender.submit(this::tryOnce).get(5, TimeUnit.SECONDS));
    }
  }

  private boolean tryOnce() {
    if (!lock.tryLock()) {
      return false;
    }
    try {
      return lock.isHeldByCurrentThread();
    } finally {
      // 锁的持有者包含线程身份，抢到锁的工作线程必须自己释放。
      lock.unlock();
    }
  }

  @Test
  void watchdogExtendsTheDeadlineWithoutAnotherLockAttempt() {
    // Canal 的消费循环可能超过初始租期。与业务一样不传固定租期，持有期间也不再重入。
    // Redis 7 的 PEXPIRETIME 返回绝对到期毫秒值。只检查 TTL 为正只能证明锁暂时存在，
    // 观察到期时刻向后移动，才能确认看门狗实际续过期。整个观察过程只读该键。
    RedisScript<Long> deadline =
        RedisScript.of("return redis.call('PEXPIRETIME', KEYS[1])", Long.class);
    List<String> keys = List.of(lock.getName());
    assertTrue(lock.tryLock());
    try {
      long initial = redis.execute(deadline, keys);
      assertTrue(initial > 0, "Lettuce 应能读到带过期时间的 Redisson 锁");
      await()
          .atMost(Duration.ofMillis(redissonClient.getConfig().getLockWatchdogTimeout()))
          .until(() -> redis.execute(deadline, keys) > initial);
      assertTrue(lock.isHeldByCurrentThread());
    } finally {
      lock.unlock();
    }
    assertFalse(redis.hasKey(lock.getName()));
  }
}
