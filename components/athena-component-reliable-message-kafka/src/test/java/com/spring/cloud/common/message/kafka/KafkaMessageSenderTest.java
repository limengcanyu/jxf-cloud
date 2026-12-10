package com.spring.cloud.common.message.kafka;

import com.spring.cloud.common.message.model.OutboxMessage;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 发送侧的核心断言：只有 broker 确认才算成功，失败与超时必须抛异常给 outbox。
 */
class KafkaMessageSenderTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<Object, Object> kafkaTemplate = mock(KafkaTemplate.class);

    @Test
    @DisplayName("发送成功：topic、key、消息头、payload 都对")
    void sendsWithKeyAndHeader() {
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        KafkaMessageSender sender = new KafkaMessageSender(kafkaTemplate, Duration.ofSeconds(5));

        sender.send(message());

        ArgumentCaptor<ProducerRecord<Object, Object>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<Object, Object> record = captor.getValue();
        assertEquals("point.increase", record.topic());
        assertEquals("msg-1", record.key());
        assertEquals("{\"amount\":10}", record.value());
        assertArrayEquals("msg-1".getBytes(StandardCharsets.UTF_8),
                record.headers().lastHeader(KafkaMessageSender.HEADER_MESSAGE_ID).value());
    }

    @Test
    @DisplayName("broker 报错时抛出异常，且异常信息带 messageId")
    void failsWhenFutureFails() {
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));
        KafkaMessageSender sender = new KafkaMessageSender(kafkaTemplate, Duration.ofSeconds(5));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> sender.send(message()));

        assertTrue(error.getMessage().contains("msg-1"), error.getMessage());
        assertTrue(error.getCause() instanceof IllegalStateException, "原始异常要保留，方便看出是 broker 不可用");
    }

    @Test
    @DisplayName("等不到 ack 时抛超时异常，不会假装成功")
    void failsWhenAckTimesOut() {
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(new CompletableFuture<>());
        KafkaMessageSender sender = new KafkaMessageSender(kafkaTemplate, Duration.ofMillis(50));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> sender.send(message()));

        assertTrue(error.getMessage().contains("超时"), error.getMessage());
    }

    @Test
    @DisplayName("线程被中断时保留中断标记并抛出")
    void failsWhenInterrupted() {
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(new CompletableFuture<>());
        KafkaMessageSender sender = new KafkaMessageSender(kafkaTemplate, Duration.ofSeconds(5));
        Thread.currentThread().interrupt();
        try {
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> sender.send(message()));
            assertTrue(error.getMessage().contains("中断"), error.getMessage());
            assertTrue(Thread.currentThread().isInterrupted(), "中断标记不能丢");
        } finally {
            Thread.interrupted();
        }
    }

    private OutboxMessage message() {
        return OutboxMessage.builder()
                .id(1L)
                .messageId("msg-1")
                .topic("point.increase")
                .payload("{\"amount\":10}")
                .build();
    }
}
