package com.citylens.service;

import com.citylens.dto.Result;
import java.util.List;
import java.util.Map;

/** 固定截止时间后只读取当时已经发生的行为，避免使用未来的访问评估过去的推荐。 */
public interface IRecommendationService {
  Result<List<Map<String, Object>>> recommend(Long user, Double x, Double y, int limit, long asOf);
}
