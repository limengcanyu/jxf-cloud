package com.spring.cloud.common.idempotent.aspect;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.common.idempotent.annotation.Idempotent;
import com.spring.cloud.common.idempotent.config.AthenaIdempotentProperties;
import com.spring.cloud.common.idempotent.enums.IdempotentType;
import com.spring.cloud.common.idempotent.exception.IdempotentException;
import com.spring.cloud.common.idempotent.store.IdempotentStore;
import com.spring.cloud.common.idempotent.support.IdempotentKeyResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * 切面单元测试：用内存 Store 顶替 Redis，只验证「占坑、放行、释放、失败策略」这些本模块职责。
 */
class IdempotentAspectTest {

    private final InMemoryIdempotentStore store = new InMemoryIdempotentStore();

    private final AthenaIdempotentProperties properties = new AthenaIdempotentProperties();

    private SampleService service;

    @BeforeEach
    void setUp() {
        IdempotentAspect aspect = new IdempotentAspect(store, new IdempotentKeyResolver(), properties);
        AspectJProxyFactory proxyFactory = new AspectJProxyFactory(new SampleService());
        proxyFactory.addAspect(aspect);
        service = proxyFactory.getProxy();
    }

    @Test
    @DisplayName("同一参数第二次提交返回 409")
    void duplicateSubmitRejected() {
        assertThat(service.create("A100")).isEqualTo("A100");

        IdempotentException exception = catchThrowableOfType(() -> service.create("A100"), IdempotentException.class);

        assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exception.getCode()).isEqualTo(IdempotentException.CODE);
        assertThat(exception.getMessage()).isEqualTo("重复提交，请稍后再试");
    }

    @Test
    @DisplayName("不同参数互不影响")
    void differentKeyPasses() {
        assertThat(service.create("A100")).isEqualTo("A100");
        assertThat(service.create("A101")).isEqualTo("A101");
    }

    @Test
    @DisplayName("业务抛异常时释放占位，允许重试")
    void releaseOnFailure() {
        catchThrowableOfType(() -> service.fail("A100"), IllegalStateException.class);

        assertThat(store.keys()).isEmpty();
        assertThat(service.create("A100")).isEqualTo("A100");
    }

    @Test
    @DisplayName("注解上的 ttlSeconds 透传到存储层")
    void customTtlApplied() {
        service.createWithTtl("A100");

        assertThat(store.lastTtl()).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    @DisplayName("未指定 TTL 时使用配置默认值")
    void defaultTtlApplied() {
        properties.setDefaultTtl(Duration.ofSeconds(30));

        service.create("A100");

        assertThat(store.lastTtl()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("自定义提示文案生效")
    void customMessageApplied() {
        service.createWithMessage("A100");

        IdempotentException exception = catchThrowableOfType(() -> service.createWithMessage("A100"), IdempotentException.class);

        assertThat(exception.getMessage()).isEqualTo("订单正在处理中");
    }

    @Test
    @DisplayName("令牌只能成功使用一次")
    void tokenConsumedOnce() {
        store.put("athena:idem:t:token-1", Duration.ofMinutes(1));

        assertThat(service.submitWithToken("token-1")).isEqualTo("token-1");

        IdempotentException exception = catchThrowableOfType(() -> service.submitWithToken("token-1"), IdempotentException.class);
        assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("未携带令牌直接拒绝")
    void tokenMissingRejected() {
        IdempotentException exception = catchThrowableOfType(() -> service.submitWithToken(" "), IdempotentException.class);

        assertThat(exception.getMessage()).isEqualTo("缺少幂等令牌");
    }

    @Test
    @DisplayName("存储不可用时 fail-open 放行")
    void failOpenAllowsRequest() {
        properties.setFailOpen(true);
        store.setFailing(true);

        assertThat(service.create("A100")).isEqualTo("A100");
    }

    @Test
    @DisplayName("存储不可用时 fail-closed 返回 503")
    void failClosedRejectsRequest() {
        store.setFailing(true);

        ApiException exception = catchThrowableOfType(() -> service.create("A100"), ApiException.class);

        assertThat(exception.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exception.getCode()).isEqualTo("503");
    }

    @Test
    @DisplayName("表达式留空时按全部入参去重")
    void emptyExpressionUsesArguments() {
        assertThat(service.createWithoutKey("A100", 2)).isEqualTo("A100");
        assertThat(service.createWithoutKey("A100", 3)).isEqualTo("A100");

        IdempotentException exception = catchThrowableOfType(() -> service.createWithoutKey("A100", 2), IdempotentException.class);
        assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
    }

    /**
     * 被测目标：注解加在方法上，通过真实 AOP 代理调用。
     */
    static class SampleService {

        @Idempotent(key = "#orderNo")
        public String create(String orderNo) {
            return orderNo;
        }

        @Idempotent(key = "#orderNo", ttlSeconds = 2)
        public String createWithTtl(String orderNo) {
            return orderNo;
        }

        @Idempotent(key = "#orderNo", message = "订单正在处理中")
        public String createWithMessage(String orderNo) {
            return orderNo;
        }

        @Idempotent(key = "#orderNo")
        public String fail(String orderNo) {
            throw new IllegalStateException("业务执行失败");
        }

        @Idempotent(type = IdempotentType.TOKEN, key = "#token")
        public String submitWithToken(String token) {
            return token;
        }

        @Idempotent
        public String createWithoutKey(String orderNo, int count) {
            return orderNo;
        }
    }

    /**
     * 内存实现：语义与 Redis 一致（putIfAbsent 原子占位、remove 消费）。
     */
    static class InMemoryIdempotentStore implements IdempotentStore {

        private final Map<String, Duration> keys = new ConcurrentHashMap<>();

        private volatile boolean failing;

        private volatile Duration lastTtl;

        @Override
        public boolean setIfAbsent(String key, Duration ttl) {
            if (failing) {
                throw new IllegalStateException("redis 不可用");
            }
            lastTtl = ttl;
            return keys.putIfAbsent(key, ttl) == null;
        }

        @Override
        public boolean consume(String key) {
            if (failing) {
                throw new IllegalStateException("redis 不可用");
            }
            return keys.remove(key) != null;
        }

        @Override
        public void release(String key) {
            keys.remove(key);
        }

        void put(String key, Duration ttl) {
            keys.put(key, ttl);
        }

        Set<String> keys() {
            return keys.keySet();
        }

        Duration lastTtl() {
            return lastTtl;
        }

        void setFailing(boolean failing) {
            this.failing = failing;
        }
    }
}
