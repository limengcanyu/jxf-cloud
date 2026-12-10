package com.spring.cloud.common.ratelimit.config;

import com.spring.cloud.common.ratelimit.aspect.RateLimitAspect;
import com.spring.cloud.common.ratelimit.service.RateLimiter;
import com.spring.cloud.common.ratelimit.store.RateLimitStore;
import com.spring.cloud.common.ratelimit.store.RedisRateLimitStore;
import com.spring.cloud.common.ratelimit.support.RateLimitKeyResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动装配测试：不启动完整应用，只验证 Bean 装配与开关。
 */
class RateLimitAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class, RateLimitAutoConfiguration.class));

    @Test
    @DisplayName("默认装配 Store、Limiter、切面与键解析器")
    void autoConfiguredByDefault() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(RateLimitStore.class);
            assertThat(context).hasSingleBean(RateLimiter.class);
            assertThat(context).hasSingleBean(RateLimitAspect.class);
            assertThat(context).hasSingleBean(RateLimitKeyResolver.class);
            assertThat(context.getBean(RateLimitStore.class)).isInstanceOf(RedisRateLimitStore.class);
            assertThat(context.getBean(AthenaRateLimitProperties.class).getKeyPrefix()).isEqualTo("athena:rate");
        });
    }

    @Test
    @DisplayName("enabled=false 时不装配任何限流 Bean")
    void disabledByProperty() {
        runner.withPropertyValues("athena.ratelimit.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(RateLimitStore.class);
            assertThat(context).doesNotHaveBean(RateLimiter.class);
            assertThat(context).doesNotHaveBean(RateLimitAspect.class);
        });
    }

    @Test
    @DisplayName("业务自定义 Store 时覆盖默认 Redis 实现")
    void customStoreWins() {
        runner.withBean(RateLimitStore.class, AlwaysPassStore::new).run(context -> {
            assertThat(context).hasSingleBean(RateLimitStore.class);
            assertThat(context.getBean(RateLimitStore.class)).isInstanceOf(AlwaysPassStore.class);
            assertThat(context).hasSingleBean(RateLimitAspect.class);
        });
    }

    /**
     * 自定义实现的最小替身，验证 @ConditionalOnMissingBean 生效。
     */
    static class AlwaysPassStore implements RateLimitStore {

        @Override
        public boolean tryAcquire(String key, int permitsPerSecond, int burstCapacity, int requested) {
            return true;
        }
    }
}
