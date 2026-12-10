package com.spring.cloud.common.message.consumer;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 MySQL 唯一索引验证消费去重：并发下只能有一次通过。
 */
class JdbcMessageDeduplicatorTest {

    private JdbcTemplate jdbcTemplate;

    private JdbcMessageDeduplicator deduplicator;

    @BeforeEach
    void setUp() {
        jdbcTemplate = MySqlOutboxSupport.jdbcTemplate(MySqlOutboxSupport.dataSource());
        MySqlOutboxSupport.clean(jdbcTemplate);
        deduplicator = new JdbcMessageDeduplicator(jdbcTemplate, "athena_consumed_message");
    }

    @Test
    @DisplayName("首次消费 true，重复消费 false")
    void firstTrueThenFalse() {
        assertThat(deduplicator.markConsumed("order-service", "m-1")).isTrue();
        assertThat(deduplicator.markConsumed("order-service", "m-1")).isFalse();
    }

    @Test
    @DisplayName("不同消费方各自独立")
    void differentConsumerIndependent() {
        assertThat(deduplicator.markConsumed("order-service", "m-2")).isTrue();
        assertThat(deduplicator.markConsumed("point-service", "m-2")).isTrue();
    }

    @Test
    @DisplayName("撤销标记后可以重新消费")
    void removeAllowsReconsume() {
        deduplicator.markConsumed("order-service", "m-3");

        deduplicator.remove("order-service", "m-3");

        assertThat(deduplicator.markConsumed("order-service", "m-3")).isTrue();
    }

    @Test
    @DisplayName("并发消费同一条消息，只有一个线程拿到 true")
    void concurrentMarkOnlyOnceSucceeds() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                tasks.add(() -> deduplicator.markConsumed("order-service", "m-concurrent"));
            }
            int success = 0;
            for (Future<Boolean> future : pool.invokeAll(tasks)) {
                if (future.get(30, TimeUnit.SECONDS)) {
                    success++;
                }
            }
            assertThat(success).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
