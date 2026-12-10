package com.spring.cloud.common.ratelimit.aspect;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.common.ratelimit.annotation.RateLimit;
import com.spring.cloud.common.ratelimit.config.AthenaRateLimitProperties;
import com.spring.cloud.common.ratelimit.exception.RateLimitException;
import com.spring.cloud.common.ratelimit.service.RateLimiter;
import com.spring.cloud.common.ratelimit.store.RateLimitStore;
import com.spring.cloud.common.ratelimit.support.RateLimitKeyResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.HttpStatus;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * 切面单元测试：内存桶顶替 Redis，只验证「解析、判定、拒绝、失败策略」。
 */
class RateLimitAspectTest {

    private final InMemoryRateLimitStore store = new InMemoryRateLimitStore();

    private final AthenaRateLimitProperties properties = new AthenaRateLimitProperties();

    private SampleService service;

    @BeforeEach
    void setUp() {
        RateLimitKeyResolver keyResolver = new RateLimitKeyResolver();
        RateLimiter rateLimiter = new RateLimiter(store, keyResolver, properties);
        AspectJProxyFactory proxyFactory = new AspectJProxyFactory(new SampleService());
        proxyFactory.addAspect(new RateLimitAspect(rateLimiter, keyResolver));
        service = proxyFactory.getProxy();
    }

    @Test
    @DisplayName("桶容量内放行，超出的请求返回 429")
    void rejectWhenBucketEmpty() {
        assertThat(service.send("13800000001")).isEqualTo("ok");
        assertThat(service.send("13800000001")).isEqualTo("ok");
        assertThat(service.send("13800000001")).isEqualTo("ok");

        RateLimitException exception = catchThrowableOfType(() -> service.send("13800000001"), RateLimitException.class);

        assertThat(exception.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(exception.getCode()).isEqualTo(RateLimitException.CODE);
        assertThat(exception.getMessage()).isEqualTo("请求过于频繁，请稍后再试");
    }

    @Test
    @DisplayName("不同限流维度的桶互不影响")
    void differentKeyHasOwnBucket() {
        assertThat(service.send("13800000001")).isEqualTo("ok");
        assertThat(service.send("13800000001")).isEqualTo("ok");
        assertThat(service.send("13800000001")).isEqualTo("ok");

        assertThat(service.send("13800000002")).isEqualTo("ok");
    }

    @Test
    @DisplayName("未指定 permits 时取配置默认值")
    void defaultPermitsApplied() {
        properties.setDefaultPermits(6);

        service.defaultRule();

        assertThat(store.lastPermits()).isEqualTo(6);
    }

    @Test
    @DisplayName("未指定 burst 时桶容量等于 permits")
    void burstDefaultsToPermits() {
        service.permitsOnly();

        assertThat(store.lastBurst()).isEqualTo(4);
    }

    @Test
    @DisplayName("显式配置的 burst 优先于默认值")
    void explicitBurstWins() {
        properties.setDefaultBurst(100);

        service.send("13800000001");

        assertThat(store.lastBurst()).isEqualTo(3);
    }

    @Test
    @DisplayName("自定义提示文案生效")
    void customMessageApplied() {
        service.customMessage();

        RateLimitException exception = catchThrowableOfType(service::customMessage, RateLimitException.class);

        assertThat(exception.getMessage()).isEqualTo("短信发送太频繁");
    }

    @Test
    @DisplayName("存储不可用时 fail-open 放行")
    void failOpenPasses() {
        store.setFailing(true);

        assertThat(service.send("13800000001")).isEqualTo("ok");
    }

    @Test
    @DisplayName("存储不可用且关闭 fail-open 时返回 503")
    void failClosedRejects() {
        properties.setFailOpen(false);
        store.setFailing(true);

        ApiException exception = catchThrowableOfType(() -> service.send("13800000001"), ApiException.class);

        assertThat(exception.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exception.getCode()).isEqualTo("503");
    }

    @Test
    @DisplayName("没有注解的方法不受限流切面影响")
    void plainMethodUntouched() {
        for (int i = 0; i < 100; i++) {
            assertThat(service.plain()).isEqualTo("ok");
        }
    }

    /**
     * 被测目标：注解加在方法上，通过真实 AOP 代理调用。
     */
    static class SampleService {

        @RateLimit(permits = 1, burst = 3, key = "#phone")
        public String send(String phone) {
            return "ok";
        }

        @RateLimit
        public String defaultRule() {
            return "ok";
        }

        @RateLimit(permits = 4)
        public String permitsOnly() {
            return "ok";
        }

        @RateLimit(permits = 1, burst = 1, key = "#phone", message = "短信发送太频繁")
        public String customMessage() {
            return "ok";
        }

        public String plain() {
            return "ok";
        }
    }

    /**
     * 内存桶：按容量扣减，不模拟时间补充（补充逻辑由 Redis 存储的集成测试覆盖）。
     */
    static class InMemoryRateLimitStore implements RateLimitStore {

        private final Map<String, AtomicInteger> buckets = new ConcurrentHashMap<>();

        private volatile boolean failing;

        private volatile int lastPermits;

        private volatile int lastBurst;

        @Override
        public boolean tryAcquire(String key, int permitsPerSecond, int burstCapacity, int requested) {
            if (failing) {
                throw new IllegalStateException("redis 不可用");
            }
            lastPermits = permitsPerSecond;
            lastBurst = burstCapacity;
            AtomicInteger bucket = buckets.computeIfAbsent(key, ignored -> new AtomicInteger(burstCapacity));
            while (true) {
                int current = bucket.get();
                if (current < requested) {
                    return false;
                }
                if (bucket.compareAndSet(current, current - requested)) {
                    return true;
                }
            }
        }

        int lastPermits() {
            return lastPermits;
        }

        int lastBurst() {
            return lastBurst;
        }

        void setFailing(boolean failing) {
            this.failing = failing;
        }
    }
}
