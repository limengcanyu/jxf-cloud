package com.spring.cloud.common.circuitbreaker.config;

import com.spring.cloud.common.circuitbreaker.support.CircuitBreakerConflictGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.circuitbreaker.Customizer;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 自动装配测试：只验证默认策略与开关，不启动真实调用链。
 */
class CircuitBreakerAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CircuitBreakerAutoConfiguration.class));

    @Test
    @DisplayName("默认装配守卫与默认策略")
    void autoConfiguredByDefault() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(CircuitBreakerConflictGuard.class);
            assertThat(context).hasSingleBean(AthenaCircuitBreakerProperties.class);
            assertThat(context).hasBean("athenaCircuitBreakerCustomizer");
            assertThat(context.getBeansOfType(Customizer.class)).isNotEmpty();
        });
    }

    @Test
    @DisplayName("配置项覆盖默认阈值")
    void propertiesOverrideDefaults() {
        runner.withPropertyValues(
                "athena.circuitbreaker.minimum-number-of-calls=3",
                "athena.circuitbreaker.failure-rate-threshold=70",
                "athena.circuitbreaker.timeout=5s").run(context -> {
            AthenaCircuitBreakerProperties properties = context.getBean(AthenaCircuitBreakerProperties.class);
            assertThat(properties.getMinimumNumberOfCalls()).isEqualTo(3);
            assertThat(properties.getFailureRateThreshold()).isEqualTo(70F);
            assertThat(properties.getTimeout()).isEqualTo(Duration.ofSeconds(5));
        });
    }

    @Test
    @DisplayName("enabled=false 时不装配守卫与策略")
    void disabledByProperty() {
        runner.withPropertyValues("athena.circuitbreaker.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(CircuitBreakerConflictGuard.class);
            assertThat(context).doesNotHaveBean("athenaCircuitBreakerCustomizer");
        });
    }
}
