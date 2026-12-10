package com.spring.cloud.alert.service.consumer;

import com.spring.cloud.common.message.kafka.ReliableKafkaListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * 通知逻辑本身的单元测试：能解析事件、坏消息必须抛出（抛出才会重投，吞掉等于通知永久丢失）。
 */
class OrderCreatedConsumerTest {

    private OrderCreatedConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new OrderCreatedConsumer(mock(ReliableKafkaListener.class));
    }

    @Test
    @DisplayName("合法事件解析后计数加一")
    void handlesValidEvent() {
        consumer.handle("order.created", """
                {"orderId":7,"userId":"u-1","commodityCode":"P001","count":2,"money":19.90,
                 "createdAt":"2026-12-10T09:00:00Z"}""");

        assertEquals(1, consumer.handledCount());
    }

    @Test
    @DisplayName("缺字段抛异常，交给重试而不是当成功")
    void throwsOnMissingFields() {
        assertThrows(IllegalArgumentException.class,
                () -> consumer.handle("order.created", "{\"commodityCode\":\"P001\"}"));
        assertEquals(0, consumer.handledCount());
    }

    @Test
    @DisplayName("非 JSON 内容抛异常")
    void throwsOnBrokenJson() {
        assertThrows(RuntimeException.class, () -> consumer.handle("order.created", "not-a-json"));
        assertEquals(0, consumer.handledCount());
    }
}
