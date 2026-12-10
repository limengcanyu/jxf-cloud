package com.spring.cloud.order.service.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.entity.Order;
import com.spring.cloud.order.service.event.OrderEventPublisher;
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

    /**
     * 可选：可靠消息组件关掉时这里为 null，下单不受影响。
     */
    @Autowired(required = false)
    private OrderEventPublisher orderEventPublisher;

    @GlobalTransactional
    @Transactional(rollbackFor = Exception.class)
    @Override
    public Result placeOrder(String userId, String commodityCode, Integer count) {
        BigDecimal orderMoney = new BigDecimal(count).multiply(new BigDecimal(5));
        Order order = new Order().setUserId(userId).setCommodityCode(commodityCode).setCount(count).setMoney(orderMoney);
        orderMapper.insert(order);
        Result result = requireSuccess(stockFeignClient.deduct(commodityCode, count));
        publishOrderCreated(order);
        return result;
    }

    @GlobalTransactional
    @Transactional(rollbackFor = Exception.class)
    @Override
    public Result placePoint(String userId, String pointCode, Integer count) {
        BigDecimal orderMoney = new BigDecimal(count).multiply(new BigDecimal(5));
        Order order = new Order().setUserId(userId).setCommodityCode(pointCode).setCount(count).setMoney(orderMoney);
        orderMapper.insert(order);
        Result result = requireSuccess(pointFeignClient.increase(pointCode, count));
        publishOrderCreated(order);
        return result;
    }

    /**
     * 事件与订单写在同一个本地事务里：下游失败时 {@link #requireSuccess} 已抛异常，
     * 这里根本走不到，outbox 那行 INSERT 与订单一起回滚。
     */
    private void publishOrderCreated(Order order) {
        if (orderEventPublisher != null) {
            orderEventPublisher.orderCreated(order);
        }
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
