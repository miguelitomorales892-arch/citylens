package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IInterestService;
import com.citylens.utils.UserHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 兴趣和行为明细属于本人，禁止接受页面提供的用户编号或伪造评估时间。 */
@RestController
@RequiredArgsConstructor
public class InterestController {
  private final IInterestService interests;

  @GetMapping("/user/interests")
  public Result<?> mine() {
    return interests.profile(UserHolder.getUser().getId(), System.currentTimeMillis(), false);
  }

  @PostMapping("/user/interests/rebuild")
  public Result<?> rebuild() {
    return interests.profile(UserHolder.getUser().getId(), System.currentTimeMillis(), true);
  }
}
