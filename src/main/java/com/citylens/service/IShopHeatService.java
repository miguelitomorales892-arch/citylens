package com.citylens.service;

import com.citylens.dto.Result;

public interface IShopHeatService {
  void refresh();

  Result ranking(int windowMinutes, int limit);
}
