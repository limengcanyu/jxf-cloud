package com.spring.cloud.common.message.consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 消费去重语义：重复消息不执行业务，业务失败要撤销标记。
 */
class ReliableMessageConsumerTest {

    private final InMemoryDeduplicator deduplicator = new InMemoryDeduplicator();

    private final ReliableMessageConsumer consumer = new ReliableMessageConsumer(deduplicator);

    @Test
    @DisplayName("首次消费执行 handler，重复消息直接跳过")
    void duplicateMessageSkipped() {
        int[] executed = {0};

        assertThat(consumer.consumeOnce("order-service", "m-1", () -> executed[0]++)).isTrue();
        assertThat(consumer.consumeOnce("order-service", "m-1", () -> executed[0]++)).isFalse();

        assertThat(executed[0]).isEqualTo(1);
    }

    @Test
    @DisplayName("业务抛异常时撤销去重标记并向上抛，允许下次重投重跑")
    void failureReleasesMarker() {
        assertThatThrownBy(() -> consumer.consumeOnce("order-service", "m-2", () -> {
            throw new IllegalStateException("业务处理失败");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(deduplicator.keys).isEmpty();
        assertThat(consumer.consumeOnce("order-service", "m-2", () -> {
        })).isTrue();
    }

    private static final class InMemoryDeduplicator implements MessageDeduplicator {

        private final Set<String> keys = new HashSet<>();

        @Override
        public boolean markConsumed(String consumer, String messageId) {
            return keys.add(consumer + ":" + messageId);
        }

        @Override
        public void remove(String consumer, String messageId) {
            keys.remove(consumer + ":" + messageId);
        }
    }
}
