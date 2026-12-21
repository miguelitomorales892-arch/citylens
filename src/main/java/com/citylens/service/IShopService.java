package com.citylens.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.citylens.dto.Result;
import com.citylens.dto.ShopSearchDTO;
import com.citylens.entity.Shop;
import java.util.List;

// MyBatis-Plus 3.5.17 将 IService 移到 spring.service 包，继续复用原有的增删改查契约。
/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IShopService extends IService<Shop> {

  Result queryById(Long id);

  Result update(Shop shop);

  Result queryShopByType(Integer typeId, Integer current, Double x, Double y);

  Result searchShops(ShopSearchDTO criteria);

  Result catalog(String keyword, Long typeId, Integer page, Integer size, String sort);

  Result queryShopsByIds(List<Long> ids);

  Result listAreas();

  Result saveShop(Shop shop);

  Result queryShopByName(String name, Integer current);

  Result queryShopDetail(Long id);

  /** 匿名浏览器访问可传访客标识，该值只进入访问统计，不参与店铺缓存和权限判断。 */
  Result queryShopDetail(Long id, String visitorId);
}
