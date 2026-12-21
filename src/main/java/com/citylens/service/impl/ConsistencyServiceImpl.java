package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.entity.BusinessOutboxTask;
import com.citylens.mapper.BlogMapper;
import com.citylens.mapper.ConsistencyMapper;
import com.citylens.mapper.InboxMapper;
import com.citylens.mapper.SocialRevisionMapper;
import com.citylens.service.IBusinessProjectionService;
import com.citylens.service.IConsistencyService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 以 MySQL 持久记录为依据。每个对象单独复核，不能拿整批扫描时的旧答案直接覆盖当前数据。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ConsistencyServiceImpl implements IConsistencyService {
  private static final List<String> KINDS = List.of("LIKE", "FOLLOW", "BLOG", "INBOX");
  private final BlogMapper blogs;
  private final ConsistencyMapper checks;
  private final SocialRevisionMapper revisions;
  private final InboxMapper messages;
  private final StringRedisTemplate redis;
  private final IBusinessProjectionService projections;
  private final TransactionTemplate tx;
  private final Map<String, Long> cursors = new HashMap<>();

  @Value("${citylens.consistency.repair-enabled:false}")
  private boolean enabled;

  private record Comparison(String actual, String expected) {
    boolean matches() {
      return actual.equals(expected);
    }
  }

  private static long number(Map<String, Object> row, String key) {
    return ((Number) row.get(key)).longValue();
  }

  @Override
  public Result<Map<String, Object>> scan(String kind, long after, int limit, boolean repair) {
    if (kind == null || !KINDS.contains(kind) || after < 0 || limit < 1 || limit > 200) {
      return Result.fail("核对类型、起始编号或批量大小无效");
    }
    List<Map<String, Object>> rows = checks.batch(kind, after, limit);
    List<Map<String, Object>> details = new ArrayList<>();
    int repaired = 0;
    for (var row : rows) {
      long user = number(row, "user_id");
      long target = number(row, "target_id");
      Comparison original = compare(kind, user, target);
      if (original == null || original.matches()) {
        continue;
      }
      String state = "DIFFERENCE";
      String current = original.actual();
      if (repair) {
        // 短暂锁冲突只重试一次。仍有差异则保留记录，避免在一条坏数据上阻塞整批核对。
        int attempts = 0;
        while (attempts < 2) {
          attempts++;
          try {
            if ("INBOX".equals(kind)) {
              // 未读数直接来自消息表，没有独立计数器。不能凭一次不一致擅自把用户的消息标为已读。
              state = "REVIEW";
              break;
            }
            refresh(kind, user, target);
            Comparison latest = compare(kind, user, target);
            current = latest == null ? "已移除" : latest.actual();
            if (latest != null && latest.matches()) {
              state = "REPAIRED";
              repaired++;
              break;
            }
            state = "REVIEW";
          } catch (RuntimeException failure) {
            state = "RETRY";
            log.warn("一致性修复暂未完成，类型 {}，目标 {}，第 {} 次", kind, target, attempts, failure);
          }
        }
        checks.audit(kind, user, target, original.actual(), current, state, attempts);
      }
      // 操作审计在服务端保留完整主键，网页无需知道关注关系两端或收件人身份。
      Map<String, Object> detail = new HashMap<>();
      if ("LIKE".equals(kind) || "BLOG".equals(kind)) {
        detail.put("target_id", target);
      }
      detail.put("before", original.actual());
      detail.put("expected", original.expected());
      detail.put("after", current);
      detail.put("state", state);
      details.add(detail);
    }
    long next = rows.size() < limit ? 0 : number(rows.getLast(), "scan_id");
    return Result.ok(
        Map.of(
            "checked",
            rows.size(),
            "differences",
            details.size(),
            "repaired",
            repaired,
            "details",
            details,
            "next",
            next));
  }

  private Comparison compare(String kind, long user, long target) {
    if ("BLOG".equals(kind)) {
      var totals = checks.totals(target);
      return totals == null
          ? null
          : new Comparison(totals.get("actual").toString(), totals.get("expected").toString());
    }
    if ("INBOX".equals(kind)) {
      // 两个统计口径处于同一事务快照，防止读到一半新消息入库被当作计数故障。
      return tx.execute(
          status ->
              new Comparison(
                  Long.toString(messages.unread(user)), Long.toString(checks.unread(user))));
    }
    var row = revisions.snapshot(kind, user, target);
    boolean like = "LIKE".equals(kind);
    boolean present = number(row, "present") == 1;
    String member = Long.toString(like ? user : target);
    String observed;
    String expected;
    if (like) {
      // 核对成员和原始点赞时间，只有人数相同并不能说明排行榜顺序正确。
      Double score = redis.opsForZSet().score("blog:liked:" + target, member);
      observed = score == null ? "无" : score.toString();
      expected = present ? Double.toString(number(row, "score")) : "无";
    } else {
      observed = String.valueOf(redis.opsForSet().isMember("follows:" + user, member));
      expected = Boolean.toString(present);
    }
    Object version =
        redis.opsForHash().get("social:version:" + kind + ":" + (like ? target : user), member);
    return new Comparison(observed + "@" + version, expected + "@" + row.get("revision"));
  }

  private void refresh(String kind, long user, long target) {
    if ("BLOG".equals(kind)) {
      // 与点赞事务先锁同一笔记，再统计真实关系数。修复不会把扫描之后的新赞覆盖掉。
      tx.executeWithoutResult(
          status -> {
            if (!blogs.selectIdForUpdate(target).isEmpty()) {
              checks.correct(target);
            }
          });
      return;
    }
    // 沿用的关系锁、当前快照和版本化 Lua。只传对象标识，不制造新点赞事件或新通知。
    BusinessOutboxTask signal = new BusinessOutboxTask();
    signal.setKind(kind);
    signal.setUserId(user);
    signal.setAggregateId(target);
    projections.project(signal);
  }

  @Scheduled(fixedDelay = 60000)
  public void repairBatch() {
    if (!enabled) {
      return;
    }
    for (String kind : KINDS) {
      // 每种类型有独立进度。重启从头核对，已正确的记录不产生新的修复流水。
      try {
        var data = scan(kind, cursors.getOrDefault(kind, 0L), 50, true).getData();
        cursors.put(kind, number(data, "next"));
      } catch (RuntimeException failure) {
        log.warn("本轮核对失败，下次从原游标重试，类型 {}", kind, failure);
      }
    }
  }
}
