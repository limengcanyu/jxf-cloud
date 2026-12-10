package com.spring.cloud.common.message.core;

import com.spring.cloud.common.message.config.ReliableMessageProperties;
import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.store.OutboxStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 投递决策：重试次数、退避时长、死信阈值与批内隔离，全部用内存 Store + 假 Sender 验证。
 */
class OutboxDispatcherTest {

    private ReliableMessageProperties properties;

    private InMemoryOutboxStore store;

    private OutboxDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        properties = new ReliableMessageProperties();
        properties.setBatchSize(10);
        properties.setMaxRetry(3);
        properties.setInitialBackoff(Duration.ofSeconds(5));
        properties.setMaxBackoff(Duration.ofSeconds(20));
        properties.setLockTimeout(Duration.ofSeconds(60));
        store = new InMemoryOutboxStore();
        store.failTopics.add("bad-topic");
        dispatcher = new OutboxDispatcher(store, message -> {
            if (store.failTopics.contains(message.topic())) {
                throw new IllegalStateException("下游 500");
            }
            store.sent.add(message.messageId());
        }, properties, "inst-a");
    }

    @Test
    @DisplayName("投递成功标记 SENT")
    void successMarksSent() {
        store.pending.add(message("m1", "ok-topic", 0));

        DispatchResult result = dispatcher.dispatchOnce();

        assertThat(result).isEqualTo(new DispatchResult(1, 1, 0, 0));
        assertThat(store.sent).containsExactly("m1");
        assertThat(store.markedSent).containsExactly(1L);
    }

    @Test
    @DisplayName("首次失败回 PENDING 并推后 next_retry_at")
    void failureSchedulesRetry() {
        store.pending.add(message("m2", "bad-topic", 0));

        DispatchResult result = dispatcher.dispatchOnce();

        assertThat(result).isEqualTo(new DispatchResult(1, 0, 1, 0));
        assertThat(store.retryDelays).hasSize(1);
        assertThat(store.retryDelays.get(0)).isBetween(Duration.ofSeconds(4), Duration.ofSeconds(6));
        assertThat(store.retryErrors.get(0)).contains("下游 500");
        assertThat(store.markedDead).isEmpty();
    }

    @Test
    @DisplayName("重试次数到上限转死信")
    void exhaustedRetryMarksDead() {
        store.pending.add(message("m3", "bad-topic", 2));

        DispatchResult result = dispatcher.dispatchOnce();

        assertThat(result).isEqualTo(new DispatchResult(1, 0, 0, 1));
        assertThat(store.markedDead).containsExactly(1L);
        assertThat(store.retryDelays).isEmpty();
    }

    @Test
    @DisplayName("批内一条失败不影响其它消息投递")
    void failureDoesNotBlockBatch() {
        store.pending.add(message("m4", "bad-topic", 0));
        store.pending.add(message("m5", "ok-topic", 0));
        store.pending.add(message("m6", "ok-topic", 0));

        DispatchResult result = dispatcher.dispatchOnce();

        assertThat(result).isEqualTo(new DispatchResult(3, 2, 1, 0));
        assertThat(store.sent).containsExactly("m5", "m6");
    }

    @Test
    @DisplayName("退避按 2 的幂增长，并被 maxBackoff 截断")
    void backoffGrowsAndCaps() {
        assertThat(dispatcher.backoff(1)).isEqualTo(Duration.ofSeconds(5));
        assertThat(dispatcher.backoff(2)).isEqualTo(Duration.ofSeconds(10));
        assertThat(dispatcher.backoff(3)).isEqualTo(Duration.ofSeconds(20));
        assertThat(dispatcher.backoff(9)).isEqualTo(Duration.ofSeconds(20));
    }

    private OutboxMessage message(String messageId, String topic, int retryCount) {
        Instant now = Instant.now();
        return OutboxMessage.builder()
                .id((long) store.pending.size() + 1)
                .messageId(messageId)
                .topic(topic)
                .payload("{}")
                .status(OutboxStatus.PENDING)
                .retryCount(retryCount)
                .nextRetryAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    /**
     * 记录调用轨迹的内存 Store：pending 模拟「已被 claim 的一批」。
     */
    private static final class InMemoryOutboxStore implements OutboxStore {

        private final List<OutboxMessage> pending = new ArrayList<>();

        private final Set<String> failTopics = new java.util.HashSet<>();

        private final List<String> sent = new ArrayList<>();

        private final List<Long> markedSent = new ArrayList<>();

        private final List<Long> markedDead = new ArrayList<>();

        private final List<Duration> retryDelays = new ArrayList<>();

        private final List<String> retryErrors = new ArrayList<>();

        private final Map<String, OutboxMessage> saved = new LinkedHashMap<>();

        @Override
        public void save(OutboxMessage message) {
            saved.put(message.messageId(), message);
        }

        @Override
        public List<OutboxMessage> claim(String owner, Instant now, Duration lockTimeout, int limit) {
            List<OutboxMessage> claimed = new ArrayList<>(pending);
            pending.clear();
            return claimed;
        }

        @Override
        public void markSent(Long id, Instant now) {
            markedSent.add(id);
        }

        @Override
        public void markRetry(Long id, String error, Instant nextRetryAt, Instant now) {
            long currentId = id == null ? 0 : id;
            retryDelays.add(Duration.between(now, nextRetryAt));
            retryErrors.add(error);
            assertThat(currentId).isPositive();
        }

        @Override
        public void markDead(Long id, String error, Instant now) {
            markedDead.add(id);
        }

        @Override
        public Optional<OutboxMessage> findByMessageId(String messageId) {
            return Optional.ofNullable(saved.get(messageId));
        }
    }
}
