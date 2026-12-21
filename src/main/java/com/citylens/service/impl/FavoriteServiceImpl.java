package com.citylens.service.impl;

import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.mapper.FavoriteMapper;
import com.citylens.service.IFavoriteService;
import com.citylens.utils.UserHolder;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class FavoriteServiceImpl implements IFavoriteService {
  private static final int MAX_IDS = 100;
  private final FavoriteMapper mapper;

  private boolean validType(String type) {
    return "shop".equals(type) || "blog".equals(type);
  }

  @Override
  @Transactional(readOnly = true)
  public Result<?> list(String type, int page, int size) {
    UserDTO user = UserHolder.getUser();
    if (user == null) {
      return Result.fail("请先登录");
    }
    if (!validType(type) || page < 1 || size < 1 || size > 50) {
      return Result.fail("收藏分类或分页参数无效");
    }
    long owner = user.getId();
    long total = mapper.count(owner, type);
    long offset = (page - 1L) * size;
    if (offset >= total) {
      return Result.ok(List.of(), total);
    }
    return "shop".equals(type)
        ? Result.ok(mapper.shops(owner, offset, size), total)
        : Result.ok(mapper.blogs(owner, offset, size), total);
  }

  @Override
  public Result<List<Long>> status(String type, String ids) {
    UserDTO user = UserHolder.getUser();
    if (user == null) {
      return Result.fail("请先登录");
    }
    if (!validType(type) || ids == null || ids.length() > MAX_IDS * 20) {
      return Result.fail("收藏分类或编号无效");
    }
    String[] values = ids.split(",", -1);
    if (values.length > MAX_IDS) {
      return Result.fail("一次最多查询 100 个收藏编号");
    }
    Set<Long> targets = new LinkedHashSet<>();
    for (String value : values) {
      if (!value.matches("[1-9][0-9]{0,18}")) {
        return Result.fail("收藏编号无效");
      }
      try {
        targets.add(Long.parseLong(value));
      } catch (NumberFormatException invalid) {
        return Result.fail("收藏编号无效");
      }
    }
    return Result.ok(mapper.savedIds(user.getId(), type, List.copyOf(targets)));
  }

  @Override
  @Transactional
  public Result<Boolean> set(String type, long id, boolean saved) {
    UserDTO user = UserHolder.getUser();
    if (user == null) {
      return Result.fail("请先登录");
    }
    if (!validType(type) || id <= 0) {
      return Result.fail("收藏分类或编号无效");
    }
    if (saved) {
      // 共享锁保证目标在本次写入完成前不会被删除，允许多人同时收藏同一目标。
      if (mapper.lockTarget(type, id) == null) {
        return Result.fail("收藏的内容已不存在");
      }
      mapper.save(user.getId(), type, id);
    } else {
      mapper.remove(user.getId(), type, id);
    }
    return Result.ok(saved);
  }
}
