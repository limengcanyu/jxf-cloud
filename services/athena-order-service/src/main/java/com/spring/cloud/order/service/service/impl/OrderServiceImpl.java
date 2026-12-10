package com.spring.cloud.order.service.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.entity.Order;
import com.spring.cloud.order.service.feign.PointFeignClient;
import com.spring.cloud.order.service.feign.StockFeignClient;
import com.spring.cloud.order.service.mapper.OrderMapper;
import com.spring.cloud.order.service.service.OrderService;
import io.seata.spring.annotation.GlobalTransactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Service
public class OrderServiceImpl extends ServiceImpl<OrderMapper, Order> implements OrderService {

    @Autowired
    private StockFeignClient stockFeignClient;

    @Autowired
    private PointFeignClient pointFeignClient;

    @Autowired
    private OrderMapper orderMapper;

    @GlobalTransactional
    @Transactional(rollbackFor = Exception.class)
    @Override
    public Result placeOrder(String userId, String commodityCode, Integer count) {
        BigDecimal orderMoney = new BigDecimal(count).multiply(new BigDecimal(5));
        Order order = new Order().setUserId(userId).setCommodityCode(commodityCode).setCount(count).setMoney(orderMoney);
        orderMapper.insert(order);
        return requireSuccess(stockFeignClient.deduct(commodityCode, count));
    }

    @GlobalTransactional
    @Transactional(rollbackFor = Exception.class)
    @Override
    public Result placePoint(String userId, String pointCode, Integer count) {
        BigDecimal orderMoney = new BigDecimal(count).multiply(new BigDecimal(5));
        Order order = new Order().setUserId(userId).setCommodityCode(pointCode).setCount(count).setMoney(orderMoney);
        orderMapper.insert(order);
        return requireSuccess(pointFeignClient.increase(pointCode, count));
    }

    /**
     * 下游返回非成功码（含熔断降级 503、超时 504）时抛 503，让本地事务一起回滚。
     */
    private Result requireSuccess(Result downstream) {
        if (downstream == null || !Result.SUCCESS_CODE.equals(downstream.getCode())) {
            String code = downstream == null ? "503" : downstream.getCode();
            String message = downstream == null ? "下游服务暂不可用，请稍后重试" : downstream.getMessage();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, code, message);
        }
        return Result.builder().code(Result.SUCCESS_CODE).message("下单成功").data(downstream.getData()).build();
    }
}
