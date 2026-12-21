package com.citylens.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.citylens.entity.SeckillVoucher;
import com.citylens.mapper.SeckillVoucherMapper;
import com.citylens.service.ISeckillVoucherService;
import org.springframework.stereotype.Service;

// MyBatis-Plus 3.5.17 将 ServiceImpl 移到 spring.service 包，继续复用原有的 Mapper 和事务支持。
/**
 * 秒杀优惠券表，与优惠券是一对一关系 服务实现类
 *
 * @author 虎哥
 * @since 2022-01-04
 */
@Service
public class SeckillVoucherServiceImpl extends ServiceImpl<SeckillVoucherMapper, SeckillVoucher>
    implements ISeckillVoucherService {}
