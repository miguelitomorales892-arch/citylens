package com.citylens.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.citylens.entity.SeckillVoucher;

// MyBatis-Plus 3.5.17 将 IService 移到 spring.service 包，继续复用原有的增删改查契约。
/**
 * 秒杀优惠券表，与优惠券是一对一关系 服务类
 *
 * @author 虎哥
 * @since 2022-01-04
 */
public interface ISeckillVoucherService extends IService<SeckillVoucher> {}
