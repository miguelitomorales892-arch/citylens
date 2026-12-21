package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IBlogCommentsService;
import com.citylens.utils.UserHolder;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 前端控制器
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@RestController
@RequestMapping("/blog-comments")
public class BlogCommentsController {

  @Resource
  private IBlogCommentsService comments;

  // 身份一律来自登录态。只允许客户端提交实际写作需要的三个字段。
  public record Draft(long blogId, long answerId, String content) {}

  @PostMapping
  public Result<?> publish(@RequestBody Draft draft) {
    return comments.publish(
        draft.blogId(), UserHolder.getUser().getId(), draft.answerId(), draft.content());
  }

  @GetMapping
  public Result<?> thread(
      @RequestParam long blogId,
      @RequestParam(defaultValue = "0") long rootId,
      @RequestParam(defaultValue = "0") long before) {
    return comments.thread(blogId, UserHolder.getUser().getId(), rootId, before);
  }

  // 使用期望状态，网络重试时不会把刚点的赞又取消。
  @PutMapping("{id}/like")
  public Result<?> like(@PathVariable("id") long id, @RequestParam boolean active) {
    return comments.like(id, UserHolder.getUser().getId(), active);
  }

  // 热门排序的翻页需要同时携带上页最后一条的分数和编号，最新排序仍使用原入口。
  @GetMapping("hot")
  public Result<?> hot(
      @RequestParam long blogId,
      @RequestParam(defaultValue = "0") long before,
      @RequestParam(defaultValue = "0") long heat) {
    return comments.hot(blogId, UserHolder.getUser().getId(), before, heat);
  }

  @DeleteMapping("{id}")
  public Result<?> delete(@PathVariable("id") long id) {
    return comments.delete(id, UserHolder.getUser().getId());
  }
}
