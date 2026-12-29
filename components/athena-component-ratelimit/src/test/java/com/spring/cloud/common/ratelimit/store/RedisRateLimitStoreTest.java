package com.spring.cloud.common.ratelimit.store;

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

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 令牌桶集成测试：真实 redis:7.4-alpine，验证 Lua 脚本的原子性与补充速率。
 */
@Testcontainers
class RedisRateLimitStoreTest {

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withExposedPorts(6379);

    private static LettuceConnectionFactory connectionFactory;

    private static StringRedisTemplate stringRedisTemplate;

    private static RateLimitStore store;

    @BeforeAll
    static void setUp() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        stringRedisTemplate = new StringRedisTemplate(connectionFactory);
        store = new RedisRateLimitStore(stringRedisTemplate);
    }

    @AfterAll
    static void tearDown() {
        connectionFactory.destroy();
    }

    @Test
    @DisplayName("桶容量内放行，超出立即拒绝")
    void rejectsAfterBurstConsumed() {
        // 补速是 1 个/秒，四次调用若跨过 1 秒（机器负载高、容器抖动），第 4 次被放行是**正确行为**。
        // 所以这里只断言「1 秒内打满桶后必须拒绝」，跨秒就换新 key 重试，连续 5 次异常才判失败。
        for (int attempt = 0; attempt < 5; attempt++) {
            String key = randomKey();
            long startedAt = System.nanoTime();

            assertThat(store.tryAcquire(key, 1, 3, 1)).isTrue();
            assertThat(store.tryAcquire(key, 1, 3, 1)).isTrue();
            assertThat(store.tryAcquire(key, 1, 3, 1)).isTrue();
            boolean fourth = store.tryAcquire(key, 1, 3, 1);
            long elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000;

            if (!fourth) {
                return;
            }
            assertThat(elapsedMillis)
                    .as("第 4 次被放行，但只用了 %d ms——1 个/秒的补速不该这么快补回，令牌桶逻辑有问题", elapsedMillis)
                    .isGreaterThanOrEqualTo(900L);
        }
        throw new AssertionError("连续 5 次都在 1 秒内打满桶后仍被放行，令牌桶逻辑有问题");
    }

    @Test
    @DisplayName("令牌按补充速率恢复")
    void refillsOverTime() throws InterruptedException {
        String key = randomKey();

        assertThat(store.tryAcquire(key, 10, 1, 1)).isTrue();
        assertThat(store.tryAcquire(key, 10, 1, 1)).isFalse();

        Thread.sleep(300);

        assertThat(store.tryAcquire(key, 10, 1, 1)).isTrue();
    }

    @Test
    @DisplayName("不同桶互不影响")
    void bucketsAreIsolated() {
        String first = randomKey();
        String second = randomKey();

        assertThat(store.tryAcquire(first, 1, 1, 1)).isTrue();
        assertThat(store.tryAcquire(first, 1, 1, 1)).isFalse();
        assertThat(store.tryAcquire(second, 1, 1, 1)).isTrue();
    }

    @Test
    @DisplayName("大并发下成功次数恰好等于桶容量")
    void concurrentNeverOverIssues() throws InterruptedException {
        String key = randomKey();
        int capacity = 5;
        int threads = 20;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLine = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(threads);
        AtomicInteger success = new AtomicInteger();

        try {
            for (int i = 0; i < threads; i++) {
                executor.execute(() -> {
                    try {
                        startLine.await(30, TimeUnit.SECONDS);
                        if (store.tryAcquire(key, 1, capacity, 1)) {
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

        assertThat(success.get()).isEqualTo(capacity);
    }

    @Test
    @DisplayName("桶键带过期时间，冷 key 不会常驻")
    void bucketKeyHasTtl() {
        String key = randomKey();

        store.tryAcquire(key, 2, 4, 1);

        Long ttl = stringRedisTemplate.getExpire(key);
        assertThat(ttl).isNotNull();
        assertThat(ttl).isGreaterThan(0);
    }

    private String randomKey() {
        return "athena:rate:test:" + UUID.randomUUID();
    }
}
