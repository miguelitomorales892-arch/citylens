package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IInboxService;
import com.citylens.service.IInboxStreamService;
import com.citylens.utils.UserHolder;
import java.util.concurrent.RejectedExecutionException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 所有入口均由登录令牌确定收件人，不提供按传入用户编号读取其他人消息的接口。 */
@RestController
@RequestMapping("/inbox")
@RequiredArgsConstructor
public class InboxController {
  private final IInboxService inbox;
  private final IInboxStreamService streams;

  // 浏览器原生重连可带 Last-Event-ID，使用 fetch 的页面显式传 after。登录凭据仅放请求头。
  @GetMapping(value = "events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public ResponseEntity<SseEmitter> events(
      @RequestHeader("authorization") String token,
      @RequestHeader(value = "Last-Event-ID", required = false) Long previous,
      @RequestParam(required = false) Long after) {
    Long cursor = after == null ? previous : after;
    if (cursor != null && cursor < 0) {
      return ResponseEntity.badRequest().build();
    }
    try {
      return ResponseEntity.ok()
          .header("Cache-Control", "no-store")
          .header("X-Accel-Buffering", "no")
          .body(streams.subscribe(UserHolder.getUser().getId(), token, cursor));
    } catch (RejectedExecutionException busy) {
      return ResponseEntity.status(503).header("Retry-After", "5").build();
    }
  }

  @GetMapping
  public Result<?> page(
      @RequestParam(defaultValue = "") String kind, @RequestParam(defaultValue = "0") long before) {
    return inbox.page(UserHolder.getUser().getId(), kind, before);
  }

  @GetMapping("unread")
  public Result<?> unread() {
    return Result.ok(inbox.unread(UserHolder.getUser().getId()));
  }

  @PutMapping("{id}/read")
  public Result<?> read(@PathVariable("id") long id) {
    return inbox.read(UserHolder.getUser().getId(), id);
  }
}
