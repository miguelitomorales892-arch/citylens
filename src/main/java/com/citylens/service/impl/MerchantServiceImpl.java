package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.mapper.MerchantMapper;
import com.citylens.mapper.VoucherRedemptionMapper;
import com.citylens.service.IActivityService;
import com.citylens.service.IMerchantService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 复用核销时的店员绑定和的统计口径，不在页面重新拼装订单、用户明细。 */
@Service
@RequiredArgsConstructor
public class MerchantServiceImpl implements IMerchantService {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private final MerchantMapper merchants;
  private final VoucherRedemptionMapper operators;
  private final IActivityService activity;

  @Value("${citylens.analytics.enabled:false}")
  private boolean enabled;

  @Override
  public Result<List<Map<String, Object>>> shops(long user) {
    return Result.ok(merchants.shops(user));
  }

  @Override
  @Transactional
  public Result<Map<String, Object>> dashboard(
      long user, long shopId, LocalDate from, LocalDate to) {
    // 0 代表管理端的全站统计，商户接口无论是否为管理员都不接受。授权共享锁持有至本次读取结束。
    if (shopId <= 0 || operators.lockOperator(shopId, user) == null) {
      return Result.fail("没有该店铺的查看权限");
    }
    if (from == null
        || to == null
        || from.getYear() < 1970
        || to.isBefore(from)
        || to.isAfter(LocalDate.now(ZONE))
        || to.isAfter(from.plusDays(30))) {
      return Result.fail("请选择截至今天的连续 1 到 31 天");
    }
    long now = System.currentTimeMillis();
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("as_of_ms", now);
    List<Map<String, Object>> daily = new ArrayList<>();
    result.put("trend", daily);
    if (!enabled) {
      // 未采集与没有生意是两种状态。没有数据来源时不把 0 发给图表冒充实际经营结果。
      result.put("status", "DISABLED");
      return Result.ok(result);
    }
    // 先按整个区间核对一次，不能把每天的去重用户与转化率简单相加。使用同一事务快照读趋势。
    Map<String, Object> summary = metrics(shopId, from, to);
    result.put("summary", summary);
    result.put("latest_event_ms", summary.get("latest_event_ms"));
    long pending = merchants.pending(shopId, start(from), start(to.plusDays(1)));
    result.put("pending", pending);
    result.put(
        "status",
        pending > 0 ? "PENDING" : summary.get("latest_event_ms") == null ? "EMPTY" : "READY");
    for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
      var row = from.equals(to) ? new LinkedHashMap<>(summary) : metrics(shopId, day, day);
      row.put("date", day.toString());
      daily.add(row);
    }
    return Result.ok(result);
  }

  private Map<String, Object> metrics(long shop, LocalDate from, LocalDate to) {
    var data = new LinkedHashMap<>(activity.report(shop, from, to).getData());
    // 支付按实际渠道拆分，零元领券按建单事件单列。已退款订单仍保留历史支付次数。
    data.putAll(merchants.extra(shop, start(from), start(to.plusDays(1))));
    return data;
  }

  private static long start(LocalDate day) {
    return day.atStartOfDay(ZONE).toInstant().toEpochMilli();
  }
}
