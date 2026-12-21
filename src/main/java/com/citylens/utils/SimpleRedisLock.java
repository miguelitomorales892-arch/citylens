package com.citylens.utils;

import cn.hutool.core.lang.UUID;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

public class SimpleRedisLock implements ILock {

  private String name;
  private StringRedisTemplate stringRedisTemplate;

  public SimpleRedisLock(String name, StringRedisTemplate stringRedisTemplate) {
    this.name = name;
    this.stringRedisTemplate = stringRedisTemplate;
  }

  private static final String KEY_PREFIX = "lock:";
  private static final String ID_PREFIX = UUID.randomUUID().toString(true) + "-";
  private static final DefaultRedisScript<Long> UNLOCK_SCRIPT;

  static {
    UNLOCK_SCRIPT = new DefaultRedisScript<>();
    UNLOCK_SCRIPT.setLocation(new ClassPathResource("unlock.lua"));
    UNLOCK_SCRIPT.setResultType(Long.class);
  }

  @Override
  public boolean tryLock(long timeoutSec) {
    // JDK 21 的 getId() 已弃用，改用不可覆盖的 threadId()，继续配合进程前缀标识持锁者。
    String threadId = ID_PREFIX + Thread.currentThread().threadId();
    // 获取锁
    Boolean success =
        stringRedisTemplate
            .opsForValue()
            .setIfAbsent(KEY_PREFIX + name, threadId, timeoutSec, TimeUnit.SECONDS);
    return Boolean.TRUE.equals(success);
  }

  @Override
  public void unlock() {
    // 解锁必须按加锁时完全相同的规则生成标识，由 Lua 比对后再删除。
    stringRedisTemplate.execute(
        UNLOCK_SCRIPT,
        Collections.singletonList(KEY_PREFIX + name),
        ID_PREFIX + Thread.currentThread().threadId());
  }
  /*@Override
  public void unlock() {
      // 获取线程标示
      String threadId = ID_PREFIX + Thread.currentThread().getId();
      // 获取锁中的标示
      String id = stringRedisTemplate.opsForValue().get(KEY_PREFIX + name);
      // 判断标示是否一致
      if(threadId.equals(id)) {
          // 释放锁
          stringRedisTemplate.delete(KEY_PREFIX + name);
      }
  }*/
}
