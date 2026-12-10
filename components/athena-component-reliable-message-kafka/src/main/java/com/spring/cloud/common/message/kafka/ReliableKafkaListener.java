package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.kafka.metrics.ConsumerMetricsRecorder;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;

/**
 * 消费侧模板：`@KafkaListener` 里只写一行，把去重、业务调用、异常传播串起来。
 * <p>
 * 顺序固定为「先占去重标记 → 跑业务 → 失败撤销标记并抛出」。Kafka 的 offset 在监听器正常返回后才提交，
 * 吞掉异常等于消息算消费了、业务没做，且去重表里已经记了一笔，后面再也补不上。
 * <p>
 * 每次调用都会向 {@link ConsumerMetricsRecorder} 记一笔结果（processed / duplicate / failed）：
 * 「重复率高」和「一直在失败」是两种完全不同的线上问题，只看日志分不出来。
 */
@Slf4j
public class ReliableKafkaListener {

    private final ReliableMessageConsumer reliableMessageConsumer;

    private final String consumerId;

    private final ConsumerMetricsRecorder metrics;

    public ReliableKafkaListener(ReliableMessageConsumer reliableMessageConsumer, String consumerId) {
        this(reliableMessageConsumer, consumerId, ConsumerMetricsRecorder.NOOP);
    }

    public ReliableKafkaListener(ReliableMessageConsumer reliableMessageConsumer, String consumerId,
                                 ConsumerMetricsRecorder metrics) {
        this.reliableMessageConsumer = reliableMessageConsumer;
        this.consumerId = consumerId;
        this.metrics = metrics;
    }

    /**
     * 处理一条记录。
     *
     * @param record      消费者记录，messageId 优先取 {@code athena-message-id} 头，缺失时回退 record key
     * @param handlerName 同一个消费方下多个 listener 之间的区分，去重键为「consumerId:handlerName」
     * @param handler     业务处理
     * @return true 表示本次真正执行了业务；false 表示重复消息被挡下
     */
    public boolean onMessage(ConsumerRecord<?, ?> record, String handlerName, ReliableMessageHandler handler) {
        String messageId = resolveMessageId(record);
        if (!StringUtils.hasText(messageId)) {
            throw new IllegalArgumentException("Kafka 消息既没有 " + KafkaMessageSender.HEADER_MESSAGE_ID
                    + " 头也没有 key，无法去重：topic=" + record.topic() + ", partition=" + record.partition()
                    + ", offset=" + record.offset());
        }
        String consumer = consumerId + ":" + handlerName;
        String payload = record.value() == null ? null : record.value().toString();
        long startNanos = System.nanoTime();
        boolean consumed;
        try {
            consumed = reliableMessageConsumer.consumeOnce(consumer, messageId,
                    () -> handler.handle(record.topic(), payload));
        } catch (RuntimeException e) {
            metrics.failed(consumer);
            throw e;
        }
        if (consumed) {
            metrics.processed(consumer, System.nanoTime() - startNanos);
        } else {
            metrics.duplicate(consumer);
            log.info("Kafka 重复消息已忽略：consumer={}, messageId={}, topic={}", consumer, messageId, record.topic());
        }
        return consumed;
    }

    /**
     * 去重键：优先取消息头，其次 record key。
     */
    public static String resolveMessageId(ConsumerRecord<?, ?> record) {
        Header header = record.headers().lastHeader(KafkaMessageSender.HEADER_MESSAGE_ID);
        if (header != null && header.value() != null) {
            return new String(header.value(), StandardCharsets.UTF_8);
        }
        return record.key() == null ? null : record.key().toString();
    }
}
