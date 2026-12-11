package com.spring.cloud.common.message.kafka.lag;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 装配开关：默认关闭、打开后三个 Bean 齐全、消费组从 {@code spring.kafka.consumer.group-id} 兜底。
 */
@DisplayName("lag 采集装配")
class ConsumerLagAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ConsumerLagAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    @DisplayName("默认不装配")
    void disabledByDefault() {
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(ConsumerLagMonitor.class);
            assertThat(context).doesNotHaveBean(ConsumerLagCollector.class);
        });
    }

    @Test
    @DisplayName("打开后装配采集器、指标与调度，并随容器启动")
    void registersBeansWhenEnabled() {
        runner.withPropertyValues(
                        "athena.reliable-message.kafka.lag.enabled=true",
                        "athena.reliable-message.kafka.lag.group-ids=athena-point",
                        "athena.reliable-message.kafka.lag.interval=30s",
                        "athena.reliable-message.kafka.lag.bootstrap-servers=localhost:9092")
                .run(context -> {
                    assertThat(context).hasSingleBean(ConsumerLagCollector.class);
                    assertThat(context).hasSingleBean(ConsumerLagMetrics.class);
                    assertThat(context.getBean(ConsumerLagMonitor.class).isRunning()).isTrue();
                });
    }

    @Test
    @DisplayName("group-ids 为空时取 spring.kafka.consumer.group-id")
    void fallsBackToSpringKafkaGroupId() {
        runner.withPropertyValues(
                        "athena.reliable-message.kafka.lag.enabled=true",
                        "spring.kafka.consumer.group-id=athena-alert",
                        "athena.reliable-message.kafka.lag.interval=30s")
                .run(context -> assertThat(context.getBean(ConsumerLagMonitor.class).isRunning()).isTrue());
    }

    @Test
    @DisplayName("两个组配置都没有时不启动调度，但容器照常起来")
    void staysIdleWithoutGroups() {
        runner.withPropertyValues("athena.reliable-message.kafka.lag.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(ConsumerLagMonitor.class);
                    assertThat(context.getBean(ConsumerLagMonitor.class).isRunning()).isFalse();
                });
    }

    @Test
    @DisplayName("没有 MeterRegistry 时不装配（采了也没地方放）")
    void requiresMeterRegistry() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConsumerLagAutoConfiguration.class))
                .withPropertyValues("athena.reliable-message.kafka.lag.enabled=true",
                        "athena.reliable-message.kafka.lag.group-ids=athena-point")
                .run(context -> assertThat(context).doesNotHaveBean(ConsumerLagMonitor.class));
    }
}
