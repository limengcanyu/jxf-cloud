package com.spring.cloud.order.service.service.impl;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.entity.Order;
import com.spring.cloud.order.service.entity.OrderRequest;
import com.spring.cloud.order.service.event.OrderEventPublisher;
import com.spring.cloud.order.service.feign.PointFeignClient;
import com.spring.cloud.order.service.feign.StockFeignClient;
import com.spring.cloud.order.service.dto.PlaceOrderRequest;
import com.spring.cloud.order.service.dto.PlaceOrderView;
import com.spring.cloud.order.service.feign.dto.StockDeductCommand;
import com.spring.cloud.order.service.mapper.OrderMapper;
import com.spring.cloud.order.service.mapper.OrderRequestMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceImplTest {

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private OrderRequestMapper orderRequestMapper;

    @Mock
    private StockFeignClient stockFeignClient;

    @Mock
    private PointFeignClient pointFeignClient;

    @Mock
    private OrderEventPublisher orderEventPublisher;

    @InjectMocks
    private OrderServiceImpl orderService;

    /**
     * 模拟 MyBatis-Plus 的自增主键回填：真实 insert 之后实体上就有 id。
     */
    private void assignIdOnInsert(int id) {
        when(orderMapper.insert(any(Order.class))).thenAnswer(invocation -> {
            invocation.<Order>getArgument(0).setId(id);
            return 1;
        });
    }

    private static Result success() {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(true).build();
    }

    @Test
    @DisplayName("下单：落订单并按 5 元单价计算金额，用订单主键做幂等键扣减库存")
    void placeOrder() {
        assignIdOnInsert(1001);
        when(stockFeignClient.deduct(any(StockDeductCommand.class))).thenReturn(success());

        Result result = orderService.placeOrder(new PlaceOrderRequest("R-1", "U000001", "product-1", 3));

        assertEquals(Result.SUCCESS_CODE, result.getCode());

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(captor.capture());
        Order saved = captor.getValue();
        assertEquals("U000001", saved.getUserId());
        assertEquals("product-1", saved.getCommodityCode());
        assertEquals(3, saved.getCount());
        assertEquals(new BigDecimal("15"), saved.getMoney());

        ArgumentCaptor<StockDeductCommand> command = ArgumentCaptor.forClass(StockDeductCommand.class);
        verify(stockFeignClient).deduct(command.capture());
        assertEquals("order-1001", command.getValue().deductNo(), "幂等键必须来自订单主键");
        PlaceOrderView view = (PlaceOrderView) result.getData();
        assertEquals(1001, view.orderId());
        assertEquals(false, view.duplicated());
        assertEquals("product-1", command.getValue().commodityCode());
        assertEquals(3, command.getValue().count());
        verify(orderEventPublisher).orderCreated(saved);
    }

    @Test
    @DisplayName("订单主键没回填时直接失败，不在没有幂等键的情况下扣库存")
    void refusesToDeductWithoutOrderId() {
        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> orderService.placeOrder(new PlaceOrderRequest("R-noid", "U000001", "product-1", 1)));

        assertTrue(exception.getMessage().contains("幂等键"));
        verify(stockFeignClient, never()).deduct(any(StockDeductCommand.class));
        verify(orderEventPublisher, never()).orderCreated(any());
    }

    @Test
    @DisplayName("下游降级返回 503 时抛 ApiException，让事务回滚")
    void downstreamDegradeRollsBack() {
        assignIdOnInsert(2002);
        when(stockFeignClient.deduct(any(StockDeductCommand.class))).thenReturn(Result.builder()
                .code("503").message("下游服务已熔断，请稍后重试").build());

        ApiException exception = assertThrows(ApiException.class,
                () -> orderService.placeOrder(new PlaceOrderRequest("R-degrade", "U000001", "product-1", 1)));

        assertEquals("503", exception.getCode());
        assertEquals("下游服务已熔断，请稍后重试", exception.getMessage());
        verify(orderEventPublisher, never()).orderCreated(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("重发同一个 requestNo：返回原订单，不再落单、不再扣库存、不再发事件")
    void replaysExistingOrder() {
        when(orderRequestMapper.insert(any(OrderRequest.class))).thenThrow(new DuplicateKeyException("uk_request_no"));
        when(orderRequestMapper.selectOne(any())).thenReturn(new OrderRequest().setRequestNo("R-dup").setOrderId(77));
        when(orderMapper.selectById(77)).thenReturn(new Order().setId(77).setUserId("U000001")
                .setCommodityCode("product-1").setCount(2).setMoney(new BigDecimal("10")));

        Result result = orderService.placeOrder(new PlaceOrderRequest("R-dup", "U000001", "product-1", 2));

        PlaceOrderView view = (PlaceOrderView) result.getData();
        assertEquals(77, view.orderId());
        assertTrue(view.duplicated());
        verify(orderMapper, never()).insert(any(Order.class));
        verify(stockFeignClient, never()).deduct(any(StockDeductCommand.class));
        verify(orderEventPublisher, never()).orderCreated(any());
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
