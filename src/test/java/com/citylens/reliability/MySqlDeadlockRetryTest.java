package com.citylens.reliability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class MySqlDeadlockRetryTest {
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final TransactionTemplate transactions = new TransactionTemplate(manager);

  private static CannotAcquireLockException failure(int code) {
    return new CannotAcquireLockException("locking", new SQLException("MySQL", "40001", code));
  }

  @Test
  void rerunsWholeCallbackOnlyAfterRollbackAndReturnsCommittedResult() {
    var first = new SimpleTransactionStatus();
    var second = new SimpleTransactionStatus();
    when(manager.getTransaction(transactions)).thenReturn(first, second);
    AtomicInteger attempts = new AtomicInteger();
    int result =
        MySqlDeadlockRetry.execute(
            transactions,
            tx -> {
              if (attempts.incrementAndGet() == 1) {
                throw failure(1213);
              }
              return 23;
            });
    assertEquals(23, result);
    assertEquals(2, attempts.get());
    InOrder order = inOrder(manager);
    order.verify(manager).getTransaction(transactions);
    order.verify(manager).rollback(first);
    order.verify(manager).getTransaction(transactions);
    order.verify(manager).commit(second);
    order.verifyNoMoreInteractions();
  }

  @Test
  void propagatesSecondDeadlockWithoutAnotherRetry() {
    checkFailure(true, 1213, 2);
  }

  @Test
  void doesNotRetryWhenJoiningAnOuterTransaction() {
    checkFailure(false, 1213, 1);
  }

  @Test
  void doesNotRetryLockWaitTimeout() {
    checkFailure(true, 1205, 1);
  }

  private void checkFailure(boolean newTransaction, int code, int expected) {
    when(manager.getTransaction(transactions))
        .thenAnswer(call -> new SimpleTransactionStatus(newTransaction));
    AtomicInteger attempts = new AtomicInteger();
    CannotAcquireLockException error = failure(code);
    Throwable thrown =
        assertThrows(
            CannotAcquireLockException.class,
            () ->
                MySqlDeadlockRetry.execute(
                    transactions,
                    tx -> {
                      attempts.incrementAndGet();
                      throw error;
                    }));
    assertSame(error, thrown);
    assertEquals(expected, attempts.get());
  }
}
