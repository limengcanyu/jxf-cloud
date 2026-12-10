package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.consumer.MessageDeduplicator;
import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 消费侧顺序：先占去重标记，再跑业务；失败要撤销标记并把异常抛出去。
 */
class ReliableKafkaListenerTest {

    private final Set<String> consumed = new HashSet<>();

    private final ReliableKafkaListener listener = new ReliableKafkaListener(
            new ReliableMessageConsumer(new InMemoryDeduplicator()), "order-service");

    @Test
    @DisplayName("首次执行，重复消息被挡下")
    void handlesOnce() {
        ConsumerRecord<String, String> record = record("msg-1");
        AtomicInteger calls = new AtomicInteger();

        assertTrue(listener.onMessage(record, "point-increase", (topic, payload) -> calls.incrementAndGet()));
        assertFalse(listener.onMessage(record, "point-increase", (topic, payload) -> calls.incrementAndGet()));

        assertEquals(1, calls.get());
    }

    @Test
    @DisplayName("不同 handler 名各自独立去重")
    void handlerNameIsolatesDeduplication() {
        ConsumerRecord<String, String> record = record("msg-1");
        AtomicInteger calls = new AtomicInteger();

        assertTrue(listener.onMessage(record, "point-increase", (topic, payload) -> calls.incrementAndGet()));
        assertTrue(listener.onMessage(record, "notice-send", (topic, payload) -> calls.incrementAndGet()));

        assertEquals(2, calls.get());
    }

    @Test
    @DisplayName("业务抛异常时撤销去重标记并把异常抛给 Kafka")
    void removesMarkOnFailure() {
        ConsumerRecord<String, String> record = record("msg-1");

        assertThrows(IllegalStateException.class,
                () -> listener.onMessage(record, "point-increase", (topic, payload) -> {
                    throw new IllegalStateException("下游挂了");
                }));

        assertTrue(consumed.isEmpty(), "失败后不能留下去重标记，否则重投永远补不上");
    }

    @Test
    @DisplayName("缺少消息头与 key 时直接拒绝，避免无键去重")
    void rejectsRecordWithoutIdentity() {
        ConsumerRecord<String, String> record = new ConsumerRecord<>("point.increase", 0, 0L, null, "{}");

        assertThrows(IllegalArgumentException.class,
                () -> listener.onMessage(record, "point-increase", (topic, payload) -> {
                }));
    }

    @Test
    @DisplayName("没有消息头时回退 record key")
    void fallsBackToKey() {
        ConsumerRecord<String, String> record = new ConsumerRecord<>("point.increase", 0, 0L, "key-1", "{}");

        assertEquals("key-1", ReliableKafkaListener.resolveMessageId(record));
    }

    private ConsumerRecord<String, String> record(String messageId) {
        ConsumerRecord<String, String> record = new ConsumerRecord<>("point.increase", 0, 0L, messageId, "{}");
        record.headers().add(KafkaMessageSender.HEADER_MESSAGE_ID, messageId.getBytes(StandardCharsets.UTF_8));
        return record;
    }

    /**
     * 内存版去重器：语义与唯一键实现一致，够验监听器的调用顺序。
     */
    private final class InMemoryDeduplicator implements MessageDeduplicator {

        @Override
        public boolean markConsumed(String consumer, String messageId) {
            return consumed.add(consumer + "|" + messageId);
        }

        @Override
        public void remove(String consumer, String messageId) {
            consumed.remove(consumer + "|" + messageId);
        }
    }
}
