package com.citylens.service.impl;

import com.citylens.mapper.BusinessOutboxMapper;
import com.citylens.service.IBusinessOutboxService;
import com.citylens.service.IOutboxRelayService;
import com.citylens.utils.CacheClient;
import jakarta.annotation.Resource;
import java.sql.Timestamp;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

// Boot 4 使用 jakarta.annotation.Resource 注入 BusinessOutboxMapper，保留原有按名称优先的装配规则。
@Slf4j
@Service
public class BusinessOutboxServiceImpl implements IBusinessOutboxService {

  @Resource
  private BusinessOutboxMapper businessOutboxMapper;

  @Resource
  private ObjectProvider<IOutboxRelayService> relay;

  private final CacheClient cache;

  public BusinessOutboxServiceImpl(CacheClient cache) {
    this.cache = cache;
  }

  @Override
  public void appendBusinessEvent(String kind, long aggregateId, Long userId) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Outbox 必须与业务写入同事务");
    }
    businessOutboxMapper.insertEvent(kind, aggregateId, userId);
  }

  @Override
  public void appendMediaDeletionEvent(String path, long userId) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("图片删除事件需要业务事务");
    }
    businessOutboxMapper.insertMediaDeletion(userId, userId, path);
  }

  @Override
  public void appendShopCacheInvalidation(long shopId) {
    appendBusinessEvent("SHOP_INVALIDATE", shopId, null);
    invalidateAfterCommit(() -> cache.invalidate("cache:shop:" + shopId));
  }

  @Override
  public void appendVoucherListInvalidation(long shopId) {
    // 与新增券共用一个事务。即使提交后进程退出，消费端仍可按店铺 ID 重做目录失效。
    appendBusinessEvent("VOUCHER_LIST_INVALIDATE", shopId, null);
    invalidateAfterCommit(() -> cache.invalidate("cache:voucher-list:" + shopId));
  }

  @Override
  public void appendGeoInvalidation(long typeId) {
    // 使用分类 ID 而不是店铺 ID，重试时无需猜测店铺搬迁前属于哪个分类。
    appendBusinessEvent("SHOP_GEO_INVALIDATE", typeId, null);
    invalidateAfterCommit(() -> cache.invalidateShopGeo(typeId));
  }

  private void invalidateAfterCommit(Runnable action) {
    // 提交前删缓存可能让并发查询把未提交前的旧目录重新填回。回滚时也无需驱逐有效缓存。
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              action.run();
            } catch (RuntimeException e) {
              log.warn("提交后失效失败，Outbox 将重试", e);
            }
          }
        });
  }

  @Override
  public void appendOrderExpirationEvent(long orderId, Long userId, Timestamp deadline) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("订单截止时间事件需要业务事务");
    }
    businessOutboxMapper.insertDeadline(orderId, userId, deadline);
  }

  @Scheduled(fixedDelayString = "${citylens.reliability.relay-delay-ms:100}")
  @Override
  public void relayOutboxBatch() {
    relay.getObject().relayOutboxBatch();
  }
}
