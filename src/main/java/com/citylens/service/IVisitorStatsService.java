package com.citylens.service;

import com.citylens.dto.Result;
import java.time.LocalDate;
import java.util.Map;

/** 只提供匿名访客和登录用户的分组统计，不向页面返回身份标识。 */
public interface IVisitorStatsService {
  void record(long shopId, String visitorId, long occurredAt);

  Result<Map<String, Object>> summary(long shopId, LocalDate end, int days);
}
