package com.spring.cloud.order.service.service;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.order.service.entity.Order;
import com.baomidou.mybatisplus.spring.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
public interface OrderService extends IService<Order> {

    Result placeOrder(String userId, String commodityCode, Integer count);

    Result placePoint(String userId, String pointCode, Integer count);
}
