package com.citylens.service.impl;

import com.citylens.analytics.BehaviorEvent;
import com.citylens.mapper.BehaviorMapper;
import com.citylens.mapper.InterestMapper;
import com.citylens.service.IBehaviorAggregationService;
import com.citylens.service.IVisitorStatsService;
import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

// Boot 4 使用 jakarta.annotation.Resource 注入 BehaviorMapper，保留原有按名称优先的装配规则。
@Service
public class BehaviorAggregationServiceImpl implements IBehaviorAggregationService {

  @Resource
  private BehaviorMapper behaviorMapper;

  @Resource
  private InterestMapper interests;

  @Resource
  private IVisitorStatsService visitors;

  private final TransactionTemplate transactions;

  public BehaviorAggregationServiceImpl(TransactionTemplate transactions) {
    this.transactions = transactions;
  }

  @Override
  public void accept(BehaviorEvent event) {
    event.validate();
    transactions.execute(
        tx -> {
          long bucket = event.getOccurredAt() / 60000 * 60000;
          // 仅提交后更新估算，冲突或回滚不会留下幽灵访客。相同事件重放也可补写丢失的估算。
          if ("VISIT".equals(event.getAction()) && event.getVisitorId() != null) {
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                  @Override
                  public void afterCommit() {
                    visitors.record(event.getShopId(), event.getVisitorId(), event.getOccurredAt());
                  }
                });
          }
          if (behaviorMapper.insertEvent(
                  event.getEventId(),
                  event.getShopId(),
                  event.getUserId(),
                  event.getAction(),
                  event.getOccurredAt(),
                  bucket,
                  event.getSchemaVersion(),
                  event.getSource(),
                  event.getObjectId(),
                  event.getVisitorId())
              == 0) {
            Map<String, Object> old = behaviorMapper.selectEvent(event.getEventId());
            if (((Number) old.get("shop_id")).longValue() != event.getShopId()
                || !Objects.equals(old.get("action"), event.getAction())
                || !Objects.equals(old.get("user_id"), event.getUserId())
                || ((Number) old.get("occurred_at_ms")).longValue() != event.getOccurredAt()
                // 相同 ID 只能重放相同业务事实，不能借重投把事件的归属换到另一张订单或另一位访客。
                || ((Number) old.get("schema_version")).intValue() != event.getSchemaVersion()
                || !Objects.equals(old.get("source"), event.getSource())
                || !Objects.equals(old.get("object_id"), event.getObjectId())
                || !Objects.equals(old.get("visitor_id"), event.getVisitorId())) {
              throw new IllegalArgumentException("同一行为事件号对应不同内容");
            }
            return null;
          }
          // 只在首次插入行为事实的同一事务中提取兴趣依据，重复投递不重复增加权重。
          if (event.getUserId() != null && event.getShopId() > 0) {
            interests.capture(event.getEventId());
          }
          // 作者热榜只统计访问、创建和支付。新增互动使用明细重算，不能写出全站 0 号门店或空热榜行。
          if (!List.of("VISIT", "ORDER", "PAID").contains(event.getAction())) {
            return null;
          }
          behaviorMapper.accumulateBucket(
              event.getShopId(),
              bucket,
              "VISIT".equals(event.getAction()) ? 1 : 0,
              "ORDER".equals(event.getAction()) ? 1 : 0,
              "PAID".equals(event.getAction()) ? 1 : 0);
          if ("VISIT".equals(event.getAction()) && event.getUserId() != null) {
            behaviorMapper.insertVisitUser(event.getShopId(), event.getUserId(), bucket);
          }
          return null;
        });
  }

  @Override
  public List<Map<String, Object>> ranking(int minutes, int limit) {
    if ((minutes != 5 && minutes != 60) || limit < 1 || limit > 100) {
      throw new IllegalArgumentException("窗口仅支持 5 或 60 分钟，条数 1～100");
    }
    long now = System.currentTimeMillis() / 60000 * 60000;
    long from = now - (minutes - 1L) * 60000;
    // COUNT DISTINCT over the entire window avoids adding per-minute UVs and over-counting
    // repeat visitors.
    return behaviorMapper.selectRanking(from, now, from, now, limit);
  }
}
