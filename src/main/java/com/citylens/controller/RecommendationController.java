package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IRecommendationService;
import com.citylens.utils.UserHolder;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 公开店铺入口可以匿名使用，只有合法登录态才加载本人的偏好。请求坐标不写入兴趣表。 */
@RestController
@RequiredArgsConstructor
public class RecommendationController {
  private final IRecommendationService recommendations;

  @GetMapping("/shop/recommendations")
  public Result<?> recommend(
      @RequestParam(required = false) Double x,
      @RequestParam(required = false) Double y,
      @RequestParam(defaultValue = "6") int limit,
      HttpServletResponse response) {
    // 公开地址也可能返回按登录偏好排序的列表，不能让中间缓存把它复用给下一位访问者。
    response.setHeader("Cache-Control", "private, no-store");
    var user = UserHolder.getUser();
    return recommendations.recommend(
        user == null ? null : user.getId(), x, y, limit, System.currentTimeMillis());
  }
}
