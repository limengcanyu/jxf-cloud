package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.kafka.metrics.ConsumerMetricsRecorder;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 监听器要按结果打点：成功一次记 processed、被去重挡下记 duplicate、业务抛异常记 failed 并继续往外抛。
 */
class ReliableKafkaListenerMetricsTest {

    private final ReliableMessageConsumer consumer = mock(ReliableMessageConsumer.class);

    private final RecordingRecorder recorder = new RecordingRecorder();

    private final ReliableKafkaListener listener = new ReliableKafkaListener(consumer, "svc", recorder);

    @Test
    @DisplayName("首次处理记 processed")
    void recordsProcessed() {
        when(consumer.consumeOnce(eq("svc:order"), eq("m-1"), any())).thenReturn(true);

        listener.onMessage(record("m-1"), "order", (topic, payload) -> {
        });

        assertEquals(List.of("processed:svc:order"), recorder.calls);
    }

    @Test
    @DisplayName("重复消息记 duplicate")
    void recordsDuplicate() {
        when(consumer.consumeOnce(eq("svc:order"), eq("m-1"), any())).thenReturn(false);

        listener.onMessage(record("m-1"), "order", (topic, payload) -> {
        });

        assertEquals(List.of("duplicate:svc:order"), recorder.calls);
    }

    @Test
    @DisplayName("业务抛异常记 failed 且原样抛出")
    void recordsFailed() {
        when(consumer.consumeOnce(eq("svc:order"), eq("m-1"), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(2);
            runnable.run();
            return true;
        });

        assertThrows(IllegalStateException.class, () -> listener.onMessage(record("m-1"), "order",
                (topic, payload) -> {
                    throw new IllegalStateException("boom");
                }));
        assertEquals(List.of("failed:svc:order"), recorder.calls);
    }

    @Test
    @DisplayName("没有 micrometer 时用 NOOP，不抛 NPE")
    void worksWithoutMetrics() {
        when(consumer.consumeOnce(anyString(), anyString(), any())).thenReturn(true);
        ReliableKafkaListener plain = new ReliableKafkaListener(consumer, "svc");

        plain.onMessage(record("m-2"), "order", (topic, payload) -> {
        });
    }

    private static ConsumerRecord<String, String> record(String messageId) {
        RecordHeaders headers = new RecordHeaders();
        headers.add(KafkaMessageSender.HEADER_MESSAGE_ID, messageId.getBytes(StandardCharsets.UTF_8));
        return new ConsumerRecord<>("order.created", 0, 0L, 0L, TimestampType.CREATE_TIME, 0, 0,
                "key", "{}", headers, Optional.empty());
    }

    private static final class RecordingRecorder implements ConsumerMetricsRecorder {

        private final List<String> calls = new ArrayList<>();

        @Override
        public void processed(String consumer, long nanos) {
            calls.add("processed:" + consumer);
        }

        @Override
        public void duplicate(String consumer) {
            calls.add("duplicate:" + consumer);
        }

        @Override
        public void failed(String consumer) {
            calls.add("failed:" + consumer);
        }
    }
}
