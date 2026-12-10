package com.spring.cloud.alert.service.consumer;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.message.kafka.ReliableKafkaListener;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 消费 {@code order.created}，把下单事件转成一条通知日志。
 *
 * <p>这是消费侧的第一个真实使用方：业务本身很轻（只打日志），目的是把
 * 「去重 + 失败重投 + 只消费不发」这套模板在线上链路里跑通。
 */
@Slf4j
@Component
public class OrderCreatedConsumer {

    /** 处理器标识，与 {@code consumer-id} 一起构成去重键。 */
    public static final String HANDLER_NAME = "order-created-notice";

    private final ReliableKafkaListener listener;

    /** 仅用于测试断言「只处理一次」，生产不依赖。 */
    private final AtomicInteger handledCount = new AtomicInteger();

    public OrderCreatedConsumer(ReliableKafkaListener listener) {
        this.listener = listener;
    }

    @KafkaListener(topics = "${alert.order-consumer.topic:order.created}",
            groupId = "${spring.kafka.consumer.group-id}")
    public void onMessage(ConsumerRecord<String, String> record) {
        listener.onMessage(record, HANDLER_NAME, this::handle);
    }

    /**
     * 通知逻辑。解析失败直接抛出，让监听器撤销去重标记并交给重试；吞异常等于通知永久丢失。
     */
    void handle(String topic, String payload) {
        JSONObject event = JSON.parseObject(payload);
        if (event == null) {
            throw new IllegalArgumentException("订单事件为空：" + payload);
        }
        Integer orderId = event.getInteger("orderId");
        String userId = event.getString("userId");
        if (orderId == null || userId == null) {
            throw new IllegalArgumentException("订单事件缺少 orderId/userId：" + payload);
        }
        log.info("订单事件通知：orderId={}, userId={}, commodityCode={}, count={}, money={}, createdAt={}",
                orderId, userId, event.getString("commodityCode"), event.getInteger("count"),
                event.getBigDecimal("money"), event.getString("createdAt"));
        handledCount.incrementAndGet();
    }

    public int handledCount() {
        return handledCount.get();
    }
}
