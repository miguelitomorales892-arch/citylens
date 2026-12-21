package com.citylens.controller;

import com.citylens.dto.Result;
import com.citylens.service.IFavoriteService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 收藏只对本人可见。读写接口均禁用浏览器及代理缓存。 */
@RestController
@RequestMapping("/favorite")
@RequiredArgsConstructor
public class FavoriteController {
  private final IFavoriteService favorites;

  @GetMapping("/list")
  public ResponseEntity<Result<?>> list(
      @RequestParam String type,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "12") int size) {
    return reply(favorites.list(type, page, size));
  }

  @GetMapping("/status")
  public ResponseEntity<Result<?>> status(@RequestParam String type, @RequestParam String ids) {
    return reply(favorites.status(type, ids));
  }

  @PutMapping("/{type}/{id}")
  public ResponseEntity<Result<?>> set(
      @PathVariable String type, @PathVariable long id, @RequestParam String saved) {
    if (!"true".equals(saved) && !"false".equals(saved)) {
      return reply(Result.fail("请指定是否收藏"));
    }
    return reply(favorites.set(type, id, Boolean.parseBoolean(saved)));
  }

  private ResponseEntity<Result<?>> reply(Result<?> body) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(body);
  }
}
