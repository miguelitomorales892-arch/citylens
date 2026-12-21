package com.citylens.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.dto.Result;
import com.citylens.entity.ShopType;
import com.citylens.mapper.ShopTypeMapper;
import com.citylens.service.IShopTypeService;
import java.util.List;
import org.springframework.stereotype.Service;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType>
    implements IShopTypeService {

  @Override
  public Result queryTypeList() {
    List<ShopType> typeList = query().orderByAsc("sort").list();
    return Result.ok(typeList);
  }
}
