package com.citylens.service;

import com.citylens.dto.Result;
import java.util.Map;

/** 检查和修复共用同一套差异判定，显式选择修复时才写入缓存及业务记录。 */
public interface IConsistencyService {
  Result<Map<String, Object>> scan(String kind, long after, int limit, boolean repair);
}
