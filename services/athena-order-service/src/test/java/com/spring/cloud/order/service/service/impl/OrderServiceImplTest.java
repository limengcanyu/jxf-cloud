package com.spring.cloud.order.service.service.impl;

import com.spring.cloud.order.service.entity.Order;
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
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class OrderServiceImplTest {

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private StockFeignClient stockFeignClient;

    @Mock
    private PointFeignClient pointFeignClient;

    @InjectMocks
    private OrderServiceImpl orderService;

    @Test
    @DisplayName("下单：落订单并按 5 元单价计算金额，同时扣减库存")
    void placeOrder() {
        orderService.placeOrder("U000001", "product-1", 3);

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(captor.capture());
        Order saved = captor.getValue();
        assertEquals("U000001", saved.getUserId());
        assertEquals("product-1", saved.getCommodityCode());
        assertEquals(3, saved.getCount());
        assertEquals(new BigDecimal("15"), saved.getMoney());

        verify(stockFeignClient).deduct("product-1", 3);
    }

    @Test
    @DisplayName("加积分：落订单并调用积分服务")
    void placePoint() {
        orderService.placePoint("U000001", "point-1", 2);

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(captor.capture());
        assertEquals(new BigDecimal("10"), captor.getValue().getMoney());

        verify(pointFeignClient).increase("point-1", 2);
    }
}
