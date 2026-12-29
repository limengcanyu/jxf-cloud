package com.spring.cloud.common.idempotent.store;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 存储层集成测试：真实 redis:7.4-alpine，验证 SETNX / DEL / TTL 的真实语义，而不是 mock 出来的「应该如此」。
 */
@Testcontainers
class RedisIdempotentStoreTest {

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;

    private static IdempotentStore store;

    @BeforeAll
    static void setUp() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        store = new RedisIdempotentStore(new StringRedisTemplate(connectionFactory));
    }

    @AfterAll
    static void tearDown() {
        connectionFactory.destroy();
    }

    @Test
    @DisplayName("占位成功后同一键再次占位失败")
    void setIfAbsentIsExclusive() {
        String key = randomKey();

        assertThat(store.setIfAbsent(key, Duration.ofMinutes(1))).isTrue();
        assertThat(store.setIfAbsent(key, Duration.ofMinutes(1))).isFalse();
    }

    @Test
    @DisplayName("消费只能成功一次")
    void consumeOnce() {
        String key = randomKey();
        store.setIfAbsent(key, Duration.ofMinutes(1));

        assertThat(store.consume(key)).isTrue();
        assertThat(store.consume(key)).isFalse();
    }

    @Test
    @DisplayName("释放后可以重新占位")
    void releaseAllowsRetry() {
        String key = randomKey();
        store.setIfAbsent(key, Duration.ofMinutes(1));

        store.release(key);

        assertThat(store.setIfAbsent(key, Duration.ofMinutes(1))).isTrue();
    }

    @Test
    @DisplayName("TTL 到期后键自动消失")
    void ttlExpires() throws InterruptedException {
        String key = randomKey();
        store.setIfAbsent(key, Duration.ofMillis(300));

        Thread.sleep(700);

        assertThat(store.setIfAbsent(key, Duration.ofMinutes(1))).isTrue();
    }

    @Test
    @DisplayName("并发抢同一个键只有一个成功")
    void concurrentOnlyOneWins() throws InterruptedException {
        String key = randomKey();
        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLine = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(threads);
        AtomicInteger success = new AtomicInteger();

        try {
            for (int i = 0; i < threads; i++) {
                executor.execute(() -> {
                    try {
                        startLine.await(30, TimeUnit.SECONDS);
                        if (store.setIfAbsent(key, Duration.ofMinutes(1))) {
                            success.incrementAndGet();
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }
            startLine.countDown();
            assertThat(finished.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }

        assertThat(success.get()).isEqualTo(1);
    }

    private String randomKey() {
        return "athena:idem:test:" + UUID.randomUUID();
    }
}
