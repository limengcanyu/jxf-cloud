package com.spring.cloud.point.service.reconcile;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 默认关闭是刻意的：对账是全表扫描，不该在每个开发环境里跑。这里钉住「不配 enabled 就没有定时器」。
 */
class PointReconcileConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(PointReconcileRepository.class, () -> mock(PointReconcileRepository.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withUserConfiguration(PointReconcileConfiguration.class);

    @Test
    @DisplayName("不配 enabled 时不装配任何对账 bean")
    void disabledByDefault() {
        runner.run(context -> {
            assertTrue(context.getBeanNamesForType(PointReconciler.class).length == 0);
            assertTrue(context.getBeanNamesForType(PointReconcileScheduler.class).length == 0);
        });
    }

    @Test
    @DisplayName("enabled=true 时装配并启动，配置能绑定")
    void startsWhenEnabled() {
        runner.withPropertyValues("athena.point.reconcile.enabled=true",
                        "athena.point.reconcile.interval=2h",
                        "athena.point.reconcile.max-mismatch=5")
                .run(context -> {
                    PointReconcileProperties properties = context.getBean(PointReconcileProperties.class);
                    assertTrue(properties.getInterval().toHours() == 2);
                    assertTrue(properties.getMaxMismatch() == 5);
                    assertTrue(context.getBean(PointReconcileScheduler.class).isRunning());
                });
    }
}
