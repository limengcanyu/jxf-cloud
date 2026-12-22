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
import com.spring.cloud.order.service.metrics.OrderRejectionMetrics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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

    @Mock
    private OrderRejectionMetrics rejectionMetrics;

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
    @DisplayName("四个参数校验分支各记自己的 reason，不是合成一个 400")
    void countsValidationRejections() {
        assertRejected(OrderRejectionMetrics.INVALID_BODY, null);

        assertRejected(OrderRejectionMetrics.INVALID_REQUEST_NO,
                new PlaceOrderRequest(" ", "U000001", "product-1", 1));
        assertRejected(OrderRejectionMetrics.INVALID_REQUEST_NO,
                new PlaceOrderRequest("R".repeat(65), "U000001", "product-1", 1));
        verify(rejectionMetrics, times(2)).record(OrderRejectionMetrics.INVALID_REQUEST_NO);

        assertRejected(OrderRejectionMetrics.INVALID_USER,
                new PlaceOrderRequest("R-1", "", "product-1", 1));
        assertRejected(OrderRejectionMetrics.INVALID_COMMODITY,
                new PlaceOrderRequest("R-1", "U000001", null, 1));
        assertRejected(OrderRejectionMetrics.INVALID_COUNT,
                new PlaceOrderRequest("R-1", "U000001", "product-1", 0));
    }

    @Test
    @DisplayName("库存返回 409 记 stock-insufficient，和下游不可用分开")
    void countsStockInsufficient() {
        assignIdOnInsert(3003);
        when(stockFeignClient.deduct(any(StockDeductCommand.class))).thenReturn(Result.builder()
                .code("409").message("库存不足").build());

        ApiException exception = assertThrows(ApiException.class,
                () -> orderService.placeOrder(new PlaceOrderRequest("R-409", "U000001", "product-1", 1)));

        assertEquals("409", exception.getCode(), "业务码原样带回，不改成 503");
        verify(rejectionMetrics).record(OrderRejectionMetrics.STOCK_INSUFFICIENT);
        verify(rejectionMetrics, never()).record(OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE);
    }

    @Test
    @DisplayName("下游为 null 或 5xx 记 downstream-unavailable")
    void countsDownstreamUnavailable() {
        assignIdOnInsert(4004);
        when(stockFeignClient.deduct(any(StockDeductCommand.class))).thenReturn(null);

        assertThrows(ApiException.class,
                () -> orderService.placeOrder(new PlaceOrderRequest("R-null", "U000001", "product-1", 1)));

        verify(rejectionMetrics).record(OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE);
    }

    @Test
    @DisplayName("幂等重放成功不记拒绝：它回答的是「有多少请求被挡回去」")
    void replayIsNotARjection() {
        when(orderRequestMapper.insert(any(OrderRequest.class))).thenThrow(new DuplicateKeyException("uk_request_no"));
        when(orderRequestMapper.selectOne(any())).thenReturn(new OrderRequest().setRequestNo("R-dup").setOrderId(77));
        when(orderMapper.selectById(77)).thenReturn(new Order().setId(77).setUserId("U000001")
                .setCommodityCode("product-1").setCount(2).setMoney(new BigDecimal("10")));

        orderService.placeOrder(new PlaceOrderRequest("R-dup", "U000001", "product-1", 2));

        verify(rejectionMetrics, never()).record(anyString());
    }

    @Test
    @DisplayName("撞号但幂等记录还没回填订单号：记 in-flight-conflict 且是 409")
    void countsInFlightConflict() {
        when(orderRequestMapper.insert(any(OrderRequest.class))).thenThrow(new DuplicateKeyException("uk_request_no"));
        when(orderRequestMapper.selectOne(any())).thenReturn(new OrderRequest().setRequestNo("R-busy"));

        ApiException exception = assertThrows(ApiException.class,
                () -> orderService.placeOrder(new PlaceOrderRequest("R-busy", "U000001", "product-1", 1)));

        assertEquals(409, exception.getStatus().value());
        verify(rejectionMetrics).record(OrderRejectionMetrics.IN_FLIGHT_CONFLICT);
    }

    @Test
    @DisplayName("同一个 requestNo 换了用户/商品/数量：409 request-no-reused，不拿旧单当答案")
    void rejectsReusedRequestNo() {
        when(orderRequestMapper.insert(any(OrderRequest.class))).thenThrow(new DuplicateKeyException("uk_request_no"));
        when(orderRequestMapper.selectOne(any())).thenReturn(new OrderRequest().setRequestNo("R-reuse").setOrderId(77));
        when(orderMapper.selectById(77)).thenReturn(new Order().setId(77).setUserId("U000001")
                .setCommodityCode("product-1").setCount(2).setMoney(new BigDecimal("10")));

        List<PlaceOrderRequest> mismatched = List.of(
                new PlaceOrderRequest("R-reuse", "U000002", "product-1", 2),
                new PlaceOrderRequest("R-reuse", "U000001", "product-2", 2),
                new PlaceOrderRequest("R-reuse", "U000001", "product-1", 3));
        for (PlaceOrderRequest request : mismatched) {
            ApiException exception = assertThrows(ApiException.class, () -> orderService.placeOrder(request),
                    "换了参数就不该装作下单成功：" + request);
            assertEquals(409, exception.getStatus().value());
            assertTrue(exception.getMessage().contains("同一个 requestNo"), exception.getMessage());
        }

        verify(rejectionMetrics, times(3)).record(OrderRejectionMetrics.REQUEST_NO_REUSED);
        verify(rejectionMetrics, never()).record(OrderRejectionMetrics.IN_FLIGHT_CONFLICT);
        verify(orderMapper, never()).insert(any(Order.class));
        verify(stockFeignClient, never()).deduct(any(StockDeductCommand.class));
        verify(orderEventPublisher, never()).orderCreated(any());
    }

    private void assertRejected(String reason, PlaceOrderRequest request) {
        assertThrows(ApiException.class, () -> orderService.placeOrder(request));
        verify(rejectionMetrics, atLeastOnce()).record(reason);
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
