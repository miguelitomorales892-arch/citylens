package com.citylens.service;

import com.citylens.dto.Result;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 页面选择门店仅用于定位，服务端每次仍要验证当前店员的授权。 */
public interface IMerchantService {
  Result<List<Map<String, Object>>> shops(long user);

  Result<Map<String, Object>> dashboard(long user, long shopId, LocalDate from, LocalDate to);
}
