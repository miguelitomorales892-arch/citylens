package com.citylens.reliability;

import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** 只适用于可整体重做的数据库短事务。回调内不得发送消息或执行其他外部操作。 */
@Slf4j
public final class MySqlDeadlockRetry {
  private static final int ER_LOCK_DEADLOCK = 1213;

  private MySqlDeadlockRetry() {}

  public static <T> T execute(TransactionTemplate transactions, TransactionCallback<T> action) {
    AtomicBoolean ownsTransaction = new AtomicBoolean();
    try {
      return transactions.execute(
          tx -> {
            ownsTransaction.set(tx.isNewTransaction());
            return action.doInTransaction(tx);
          });
    } catch (DataAccessException failure) {
      // 参与调用方事务时，只有调用方能重做完整事务。锁等待超时也不等同于死锁回滚。
      if (!ownsTransaction.get()
          || !(failure.getMostSpecificCause() instanceof SQLException sql)
          || sql.getErrorCode() != ER_LOCK_DEADLOCK) {
        throw failure;
      }
      // execute 抛出时已经完成回滚。退避期间不占用事务连接，第二次失败直接交给上层。
      log.warn("MySQL 1213 死锁已回滚，将重试一次数据库短事务");
      try {
        Thread.sleep(ThreadLocalRandom.current().nextLong(10, 31));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw failure;
      }
      return transactions.execute(action);
    }
  }
}
