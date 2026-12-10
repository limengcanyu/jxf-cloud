package com.spring.cloud.point.service.consumer;

import com.spring.cloud.common.message.kafka.ReliableKafkaListener;
import com.spring.cloud.point.service.credit.PointRewardRule;
import com.spring.cloud.point.service.service.PointService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 消费者只负责「解析事件 → 交给入账服务」，幂等由 {@code point_flow} 唯一键保证，所以这里断言调用参数。
 */
class OrderCreatedPointConsumerTest {

    private PointService pointService;

    private OrderCreatedPointConsumer consumer;

    @BeforeEach
    void setUp() {
        pointService = mock(PointService.class);
        consumer = new OrderCreatedPointConsumer(mock(ReliableKafkaListener.class), new PointRewardRule(), pointService);
    }

    @Test
    @DisplayName("按 userId 入账，messageId 由订单 id 推导")
    void creditsWithDerivedMessageId() {
        when(pointService.creditOnce(anyString(), anyString(), anyInt(), anyInt())).thenReturn(true);

        consumer.handle("order.created", """
                {"orderId":42,"userId":"U000001","commodityCode":"P001","count":2,"money":10.00,
                 "createdAt":"2026-12-10T09:00:00Z"}""");

        verify(pointService).creditOnce("order-created:42", "U000001", 10, 42);
        assertEquals(1, consumer.creditedCount());
    }

    @Test
    @DisplayName("已入账（服务返回 false）时不计入成功数")
    void countsOnlyNewCredits() {
        when(pointService.creditOnce(anyString(), anyString(), anyInt(), anyInt())).thenReturn(false);

        consumer.handle("order.created", """
                {"orderId":43,"userId":"U000001","money":5.00}""");

        assertEquals(0, consumer.creditedCount());
    }

    @Test
    @DisplayName("金额不足 1 元不入账，也不建空账户")
    void skipsTinyAmount() {
        consumer.handle("order.created", """
                {"orderId":44,"userId":"U000001","money":0.50}""");

        verify(pointService, never()).creditOnce(anyString(), anyString(), anyInt(), eq(44));
        assertEquals(0, consumer.creditedCount());
    }

    @Test
    @DisplayName("缺字段或非 JSON 一律抛出，交给重试")
    void throwsOnBrokenEvent() {
        assertThrows(IllegalArgumentException.class,
                () -> consumer.handle("order.created", "{\"orderId\":45,\"money\":5.00}"));
        assertThrows(IllegalArgumentException.class,
                () -> consumer.handle("order.created", "{\"orderId\":46,\"userId\":\"U1\"}"));
        assertThrows(RuntimeException.class, () -> consumer.handle("order.created", "not-a-json"));
        verify(pointService, never()).creditOnce(anyString(), anyString(), anyInt(), anyInt());
    }
}
