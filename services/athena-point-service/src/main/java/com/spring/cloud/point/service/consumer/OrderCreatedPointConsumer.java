package com.spring.cloud.point.service.consumer;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.message.kafka.ReliableKafkaListener;
import com.spring.cloud.point.service.credit.PointRewardRule;
import com.spring.cloud.point.service.service.PointService;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 消费 {@code order.created} 给下单用户加积分。
 *
 * <p>与 order-service 里 {@code placePoint} 的同步 Feign 调用不重叠：那条是 Seata 演示路径，
 * 按传入的 {@code point-1}/{@code point-2} 记账；这里按 {@code userId} 记账，是用户积分账户的唯一入口。
 *
 * <p>幂等有两层：外层是消费去重表（短期，会被归档），内层是 {@code point_flow.uk_message_id}（永久）。
 */
@Slf4j
@Component
public class OrderCreatedPointConsumer {

    /** 处理器标识，与 {@code consumer-id} 一起构成去重键。 */
    public static final String HANDLER_NAME = "point-credit";

    private final ReliableKafkaListener listener;

    private final PointRewardRule rewardRule;

    private final PointService pointService;

    /** 仅用于测试断言「只入账一次」，生产不依赖。 */
    private final AtomicInteger creditedCount = new AtomicInteger();

    public OrderCreatedPointConsumer(ReliableKafkaListener listener, PointRewardRule rewardRule,
                                     PointService pointService) {
        this.listener = listener;
        this.rewardRule = rewardRule;
        this.pointService = pointService;
    }

    @KafkaListener(topics = "${point.order-consumer.topic:order.created}",
            groupId = "${spring.kafka.consumer.group-id}")
    public void onMessage(ConsumerRecord<String, String> record) {
        listener.onMessage(record, HANDLER_NAME, this::handle);
    }

    /**
     * 解析失败一律抛出：吞掉的话去重标记会被保留，这笔积分就永远补不回来了。
     * 重试耗尽后的结果是「少加一笔」，比「多加一笔」安全。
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
        BigDecimal money = event.getBigDecimal("money");
        if (money == null) {
            throw new IllegalArgumentException("订单事件缺少 money：" + payload);
        }

        int points = rewardRule.reward(money);
        if (points <= 0) {
            log.info("订单金额不足 1 元，不产生积分：orderId={}, money={}", orderId, money);
            return;
        }

        // 与生产侧一致：messageId 由订单 id 推导，人工补发时也能对上同一笔
        String messageId = "order-created:" + orderId;
        if (pointService.creditOnce(messageId, userId, points, orderId)) {
            creditedCount.incrementAndGet();
        }
    }

    public int creditedCount() {
        return creditedCount.get();
    }
}
