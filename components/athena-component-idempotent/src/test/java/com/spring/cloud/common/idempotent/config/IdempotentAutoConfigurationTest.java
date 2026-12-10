package com.spring.cloud.common.idempotent.config;

import com.spring.cloud.common.idempotent.aspect.IdempotentAspect;
import com.spring.cloud.common.idempotent.service.IdempotentTokenService;
import com.spring.cloud.common.idempotent.store.IdempotentStore;
import com.spring.cloud.common.idempotent.support.IdempotentKeyResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动装配测试：不启动完整应用，只验证 Bean 的装配与开关。
 */
class IdempotentAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class, IdempotentAutoConfiguration.class));

    @Test
    @DisplayName("默认装配 Store、切面、令牌服务与键解析器")
    void autoConfiguredByDefault() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(IdempotentStore.class);
            assertThat(context).hasSingleBean(IdempotentAspect.class);
            assertThat(context).hasSingleBean(IdempotentTokenService.class);
            assertThat(context).hasSingleBean(IdempotentKeyResolver.class);
            assertThat(context.getBean(AthenaIdempotentProperties.class).getKeyPrefix()).isEqualTo("athena:idem");
        });
    }

    @Test
    @DisplayName("enabled=false 时不装配任何幂等 Bean")
    void disabledByProperty() {
        runner.withPropertyValues("athena.idempotent.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(IdempotentStore.class);
            assertThat(context).doesNotHaveBean(IdempotentAspect.class);
            assertThat(context).doesNotHaveBean(IdempotentTokenService.class);
        });
    }

    @Test
    @DisplayName("业务自定义 Store 时覆盖默认 Redis 实现")
    void customStoreWins() {
        runner.withBean(IdempotentStore.class, NoopStore::new).run(context -> {
            assertThat(context).hasSingleBean(IdempotentStore.class);
            assertThat(context.getBean(IdempotentStore.class)).isInstanceOf(NoopStore.class);
            assertThat(context).hasSingleBean(IdempotentAspect.class);
        });
    }

    /**
     * 自定义实现的最小替身，验证 @ConditionalOnMissingBean 生效。
     */
    static class NoopStore implements IdempotentStore {

        @Override
        public boolean setIfAbsent(String key, Duration ttl) {
            return true;
        }

        @Override
        public boolean consume(String key) {
            return true;
        }

        @Override
        public void release(String key) {
            // 无状态实现，无需处理
        }
    }
}
