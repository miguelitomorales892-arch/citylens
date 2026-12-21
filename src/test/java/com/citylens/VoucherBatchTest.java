package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.citylens.entity.Voucher;
import com.citylens.mapper.VoucherMapper;
import com.citylens.service.impl.VoucherServiceImpl;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

class VoucherBatchTest {
  private final VoucherServiceImpl service = new VoucherServiceImpl();
  private final VoucherMapper mapper = mock(VoucherMapper.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

  @BeforeEach
  void setup() {
    ReflectionTestUtils.setField(service, "baseMapper", mapper);
    ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
  }

  @Test
  void rejectsInvalidIdsAndBoundsWorkBeforeDeduplication() {
    assertFalse(service.queryVoucherBatch(null).getSuccess());
    assertFalse(service.queryVoucherBatch(List.of()).getSuccess());
    assertFalse(service.queryVoucherBatch(Arrays.asList(1L, null)).getSuccess());
    assertFalse(service.queryVoucherBatch(List.of(1L, 0L)).getSuccess());
    assertFalse(service.queryVoucherBatch(List.of(-1L)).getSuccess());
    assertFalse(service.queryVoucherBatch(Collections.nCopies(21, 1L)).getSuccess());
    verifyNoInteractions(mapper, redis);
  }

  @Test
  void fullPageWithoutFlashSalesSkipsRedis() {
    List<Long> ids = LongStream.rangeClosed(1, 20).boxed().toList();
    Voucher ordinary = new Voucher().setId(41L).setType(0).setShopId(20L);
    when(mapper.selectActiveForShops(ids)).thenReturn(List.of(ordinary));
    assertTrue(service.queryVoucherBatch(ids).getData().getFirst().getOrderable());
    verify(mapper).selectActiveForShops(ids);
    verifyNoMoreInteractions(mapper);
    verifyNoInteractions(redis);
  }

  @Test
  void oneSqlAndOneAdmissionCheckAcrossMultipleShops() {
    List<Voucher> rows =
        List.of(
            timed(901, 3),
            new Voucher().setId(902L).setType(0).setShopId(3L),
            timed(903, 1),
            timed(904, 1).setStock(0),
            timed(905, 2).setBeginTime(LocalDateTime.now().plusMinutes(10)),
            timed(906, 2).setEndTime(LocalDateTime.now().minusMinutes(10)));
    List<Long> shops = List.of(3L, 1L, 2L);
    when(mapper.selectActiveForShops(shops)).thenReturn(rows);
    List<String> keys =
        LongStream.of(901, 903, 904, 905, 906)
            .boxed()
            .flatMap(id -> List.of("seckill:activity:" + id, "seckill:stock:" + id).stream())
            .toList();
    when(redis.execute(any(RedisScript.class), eq(keys))).thenReturn(List.of(1L, 0L, 1L, 1L, 1L));

    List<Voucher> result = service.queryVoucherBatch(List.of(3L, 1L, 3L, 2L)).getData();
    assertEquals(
        List.of(true, true, false, false, false, false),
        result.stream().map(Voucher::getOrderable).toList());
    verify(mapper).selectActiveForShops(shops);
    verify(redis).execute(any(RedisScript.class), eq(keys));
    verifyNoMoreInteractions(mapper, redis);
  }

  @Test
  void redisOutageLeavesOrdinaryVouchersAvailableButClosesFlashSales() {
    when(mapper.selectActiveForShops(List.of(1L)))
        .thenReturn(List.of(timed(901, 1), new Voucher().setType(0).setShopId(1L)));
    when(redis.execute(any(RedisScript.class), anyList()))
        .thenThrow(new RedisConnectionFailureException("offline"));
    List<Voucher> rows = service.queryVoucherBatch(List.of(1L)).getData();
    assertFalse(rows.getFirst().getOrderable());
    assertTrue(rows.getLast().getOrderable());
  }

  private Voucher timed(long id, long shopId) {
    return new Voucher()
        .setId(id)
        .setType(1)
        .setShopId(shopId)
        .setStock(3)
        .setBeginTime(LocalDateTime.now().minusHours(1))
        .setEndTime(LocalDateTime.now().plusHours(1));
  }
}
