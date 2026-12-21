package com.citylens.service;

import com.citylens.dto.Result;
import java.util.Map;

/** 固定评估时刻是为了可重复验证衰减结果。对外仅开放当前账号截至当前时刻的兴趣分。 */
public interface IInterestService {
  Result<Map<String, Object>> profile(long user, long asOf, boolean rebuild);
}
