package com.spring.cloud.order.service.service;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.order.service.dto.PlaceOrderRequest;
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

    /**
     * 下单（幂等）。同一个 {@code requestNo} 重复提交只落一笔订单、只扣一次库存。
     *
     * @param request 请求体，不能为空；{@code requestNo}、{@code userId}、{@code commodityCode} 必填
     * @return {@code data} 是订单视图；重发时 {@code duplicated=true} 且 {@code orderId} 是原来那笔
     * @throws com.spring.cloud.common.exception.ApiException 400 参数非法 / 503 下游不可用
     */
    Result placeOrder(PlaceOrderRequest request);

    Result placePoint(String userId, String pointCode, Integer count);
}
