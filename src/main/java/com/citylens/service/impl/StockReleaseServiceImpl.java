package com.citylens.service.impl;

import com.citylens.mapper.StockReleaseMapper;
import com.citylens.reliability.RedisScripts;
import com.citylens.service.IStockReleaseService;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 分两步修复库存。MySQL 用订单主键去重，Redis 用 Lua 记录同一订单第一次加库存前的值。 */
@Service
@RequiredArgsConstructor
public class StockReleaseServiceImpl implements IStockReleaseService {
  private static final DefaultRedisScript<Long> RELEASE = RedisScripts.number("stock-release.lua");
  private final StockReleaseMapper records;
  private final TransactionTemplate tx;
  private final RedissonClient redisson;
  private final StringRedisTemplate redis;

  private record Pending(long userId, int ceiling) {}

  @Override
  public int reconcile(long voucherId) {
    // 与整场活动的暂停恢复串行，避免刚用数据库库存覆盖 Redis，又对同一笔退款加一。
    RLock lock = redisson.getLock("lock:publish:" + voucherId);
    if (!lock.tryLock()) {
      return 0;
    }
    try {
      int finished = 0;
      for (long id : records.candidates(voucherId)) {
        Pending pending = tx.execute(status -> reserve(id, voucherId));
        if (pending == null) {
          continue;
        }
        // 数据库先提交。若进程在 Redis 成功后退出，下轮脚本返回原值，只需补记 DONE。
        Long before =
            redis.execute(
                RELEASE,
                List.of(
                    "seckill:stock:" + voucherId,
                    "seckill:requests:" + voucherId,
                    "seckill:released:" + voucherId),
                Long.toString(pending.userId()),
                Long.toString(id),
                Integer.toString(pending.ceiling()));
        if (before != null && before >= 0) {
          finished += records.finish(id, Math.toIntExact(before), Math.toIntExact(before + 1));
        }
      }
      return finished;
    } finally {
      lock.unlock();
    }
  }

  private Pending reserve(long id, long voucherId) {
    // 预约必须已履约且人与券都匹配。仅有预占、未核实的支付、退款中的订单一律原样保留。
    Map<String, Object> order = records.lockEligible(id, voucherId);
    if (order == null) {
      return null;
    }
    Integer stock = records.lockStock(voucherId);
    if (stock == null || stock < 0) {
      return null;
    }
    Map<String, Object> previous = records.lockRelease(id);
    if (previous == null) {
      if (records.restore(voucherId) != 1) {
        return null;
      }
      String reason = ((Number) order.get("status")).intValue() == 4 ? "CANCELLED" : "REFUNDED";
      if (records.record(id, voucherId, reason, stock, stock + 1) != 1) {
        throw new IllegalStateException("未登记库存变动，回滚本次返还");
      }
      stock++;
    } else if (!"PENDING".equals(previous.get("state"))) {
      return null;
    }
    return new Pending(((Number) order.get("user_id")).longValue(), stock);
  }
}
