package com.citylens.service;

import com.citylens.dto.Result;
import java.time.LocalDate;
import java.util.Map;

/** 行为采集与报表共享事件定义，报表使用日期区间而非服务器所在时区。 */
public interface IActivityService {
  void record(String action, long shop, long user, long object, String reference);

  void claim(long voucher, long user, long order);

  Result<Map<String, Object>> report(long shop, LocalDate from, LocalDate to);
}
