package com.spring.cloud.order.service.event;

import com.alibaba.fastjson2.JSON;
import com.spring.cloud.common.message.core.OutboxMessagePublisher;
import com.spring.cloud.order.service.entity.Order;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * 把订单事件写进本地消息表，由后台调度投递到 Kafka。
 * <p>
 * 不在业务方法里直接发 Kafka：那样是双写，订单提交了而 Kafka 挂了就永久丢消息。写 outbox 与插订单
 * 共用一个本地事务，事务提交即「消息一定会发」。
 * <p>
 * {@code athena.reliable-message.enabled=false} 时拿不到 publisher，只记一条 warn，下单照常成功——
 * 发事件是下单的附加动作，不是前置条件。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "athena.order.event", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OrderEventPublisher {

    /**
     * 下单事件的主题，消费方按这个主题订阅。
     */
    public static final String DEFAULT_TOPIC = "order.created";

    private final ObjectProvider<OutboxMessagePublisher> outboxPublisher;

    private final String topic;

    public OrderEventPublisher(ObjectProvider<OutboxMessagePublisher> outboxPublisher,
                               @Value("${athena.order.event.topic:" + DEFAULT_TOPIC + "}") String topic) {
        this.outboxPublisher = outboxPublisher;
        this.topic = topic;
    }

    /**
     * 订单落库后发布事件。调用方必须在事务内、且下游调用已成功之后调用。
     */
    public void orderCreated(Order order) {
        OutboxMessagePublisher publisher = outboxPublisher.getIfAvailable();
        if (publisher == null) {
            log.warn("可靠消息组件未装配，跳过 {}：orderId={}", topic, order.getId());
            return;
        }
        String messageId = "order-created:" + order.getId();
        OrderCreatedEvent event = new OrderCreatedEvent(order.getId(), order.getUserId(),
                order.getCommodityCode(), order.getCount(), order.getMoney(), Instant.now());
        publisher.publish(messageId, topic, JSON.toJSONString(event));
        log.info("订单事件已写入本地消息表：messageId={}, topic={}", messageId, topic);
    }
}
