package com.citylens.reliability;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.citylens.entity.SeckillReservation;
import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.mapper.SeckillReservationMapper;
import com.citylens.service.IVoucherOrderService;
import com.citylens.service.impl.SeckillServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

class SeckillMessageTest {
  @Test
  @SuppressWarnings("unchecked")
  void registrationOutageDoesNotAcknowledgeOrQuarantineAnUnregisteredRequest() {
    SeckillReservationMapper reservations = mock(SeckillReservationMapper.class);
    doThrow(new DataAccessResourceFailureException("database unavailable"))
        .when(reservations)
        .insertReservation(anyLong(), anyLong(), anyLong());
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    ObjectProvider<IVoucherOrderService> orders = mock(ObjectProvider.class);
    SeckillServiceImpl worker =
        new SeckillServiceImpl(
            redis,
            // 登记现在也要写分析任务，使用真实事务模板让登记失败分支确实被执行。
            new TransactionTemplate(
                mock(org.springframework.transaction.PlatformTransactionManager.class)),
            mock(RedissonClient.class),
            orders,
            new SimpleMeterRegistry());
    ReflectionTestUtils.setField(worker, "seckillReservationMapper", reservations);
    BusinessOutboxMapper outbox = mock(BusinessOutboxMapper.class);
    ReflectionTestUtils.setField(worker, "businessOutboxMapper", outbox);
    Map<Object, Object> payload = new HashMap<>();
    payload.put("id", "123");
    payload.put("voucherId", "456");
    payload.put("userId", "789");
    ReflectionTestUtils.invokeMethod(
        worker,
        "handleOrderStreamMessage",
        MapRecord.create(SeckillServiceImpl.STREAM, payload).withId(RecordId.of("1-0")));
    verify(reservations).insertReservation(123L, 456L, 789L);
    verifyNoMoreInteractions(reservations);
    // 资格没有登记成功，不得提前确认消费、启动建单或登记后续业务事件。
    verifyNoInteractions(redis, orders, outbox);
    worker.stop();
  }

  @ParameterizedTest
  @ValueSource(strings = {"SUCCESS", "FAILED"})
  @SuppressWarnings("unchecked")
  void terminalFulfillmentReplayDoesNotCreateAnotherOrderOrEvent(String state) {
    // 已履约的消息重放不能重复建单，已失败的消息也不能重新建单。
    // 在消息入口检查这两条分支，再由真实数据库集成测试核对首次建单事件的编号和数量。
    SeckillReservation terminal = new SeckillReservation();
    terminal.setState(state);
    SeckillReservationMapper reservations = mock(SeckillReservationMapper.class);
    when(reservations.selectFulfillment(123L)).thenReturn(terminal);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    BusinessOutboxMapper outbox = mock(BusinessOutboxMapper.class);
    ObjectProvider<IVoucherOrderService> orders = mock(ObjectProvider.class);
    SeckillServiceImpl worker =
        new SeckillServiceImpl(
            redis,
            mock(TransactionTemplate.class),
            mock(RedissonClient.class),
            orders,
            new SimpleMeterRegistry());
    ReflectionTestUtils.setField(worker, "seckillReservationMapper", reservations);
    ReflectionTestUtils.setField(worker, "businessOutboxMapper", outbox);
    try {
      worker.fulfillReservationFromMessage(123L);
      verify(reservations).selectFulfillment(123L);
      verifyNoInteractions(orders, outbox, redis);
    } finally {
      worker.stop();
    }
  }
}
