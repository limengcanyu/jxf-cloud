package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.transport.MessageSender;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 把 outbox 消息送到 Kafka。
 * <p>
 * 与常见写法最大的区别是<b>阻塞等 broker ack</b>：异步回调失败只记日志，拿到 outbox 场景里就是
 * 「消息丢了但状态标了 SENT」，永远不会有下一次重投。这里只有 ack 成功才返回，失败一律抛异常，
 * 交给 {@code OutboxDispatcher} 走指数退避。
 */
@Slf4j
public class KafkaMessageSender implements MessageSender {

    /**
     * 消息 ID 头，消费侧优先读它；缺失时回退 record key。
     */
    public static final String HEADER_MESSAGE_ID = "athena-message-id";

    private final KafkaTemplate<Object, Object> kafkaTemplate;

    private final Duration sendTimeout;

    public KafkaMessageSender(KafkaTemplate<Object, Object> kafkaTemplate, Duration sendTimeout) {
        this.kafkaTemplate = kafkaTemplate;
        this.sendTimeout = sendTimeout;
    }

    @Override
    public void send(OutboxMessage message) {
        ProducerRecord<Object, Object> record = new ProducerRecord<>(message.topic(), message.messageId(),
                message.payload());
        record.headers().add(HEADER_MESSAGE_ID, message.messageId().getBytes(StandardCharsets.UTF_8));
        try {
            kafkaTemplate.send(record).get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
            log.debug("Kafka 发送成功：topic={}, messageId={}", message.topic(), message.messageId());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kafka 发送被中断：" + message.messageId(), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("Kafka 发送失败：" + message.messageId(), cause);
        } catch (TimeoutException e) {
            throw new IllegalStateException("Kafka 发送超时（" + sendTimeout.toMillis() + "ms）：" + message.messageId(), e);
        }
    }
}
