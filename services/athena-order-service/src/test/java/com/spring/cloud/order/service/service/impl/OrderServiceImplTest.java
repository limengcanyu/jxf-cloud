package com.spring.cloud.order.service.service.impl;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.entity.Order;
import com.spring.cloud.order.service.event.OrderEventPublisher;
import com.spring.cloud.order.service.feign.PointFeignClient;
import com.spring.cloud.order.service.feign.StockFeignClient;
import com.spring.cloud.order.service.mapper.OrderMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceImplTest {

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private StockFeignClient stockFeignClient;

    @Mock
    private PointFeignClient pointFeignClient;

    @Mock
    private OrderEventPublisher orderEventPublisher;

    @InjectMocks
    private OrderServiceImpl orderService;

    private static Result success() {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(true).build();
    }

    @Test
    @DisplayName("下单：落订单并按 5 元单价计算金额，同时扣减库存")
    void placeOrder() {
        when(stockFeignClient.deduct("product-1", 3)).thenReturn(success());

        Result result = orderService.placeOrder("U000001", "product-1", 3);

        assertEquals(Result.SUCCESS_CODE, result.getCode());

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(captor.capture());
        Order saved = captor.getValue();
        assertEquals("U000001", saved.getUserId());
        assertEquals("product-1", saved.getCommodityCode());
        assertEquals(3, saved.getCount());
        assertEquals(new BigDecimal("15"), saved.getMoney());

        verify(stockFeignClient).deduct("product-1", 3);
        verify(orderEventPublisher).orderCreated(saved);
    }

    @Test
    @DisplayName("下游降级返回 503 时抛 ApiException，让事务回滚")
    void downstreamDegradeRollsBack() {
        when(stockFeignClient.deduct(anyString(), anyInt())).thenReturn(Result.builder()
                .code("503").message("下游服务已熔断，请稍后重试").build());

        ApiException exception = assertThrows(ApiException.class,
                () -> orderService.placeOrder("U000001", "product-1", 1));

        assertEquals("503", exception.getCode());
        assertEquals("下游服务已熔断，请稍后重试", exception.getMessage());
        verify(orderEventPublisher, never()).orderCreated(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("加积分：落订单并调用积分服务")
    void placePoint() {
        when(pointFeignClient.increase("point-1", 2)).thenReturn(success());

        orderService.placePoint("U000001", "point-1", 2);

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(captor.capture());
        assertEquals(new BigDecimal("10"), captor.getValue().getMoney());

        verify(pointFeignClient).increase("point-1", 2);
        verify(orderEventPublisher).orderCreated(captor.getValue());
    }
}
