package com.citylens.service;

import com.citylens.dto.Result;
import java.util.List;

/** 收藏归属始终取自当前会话，调用方不能传入用户编号。 */
public interface IFavoriteService {
  Result<?> list(String type, int page, int size);

  Result<List<Long>> status(String type, String ids);

  Result<Boolean> set(String type, long id, boolean saved);
}
