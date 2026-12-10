package com.spring.cloud.point.service.reconcile;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 对账默认关闭（{@code athena.point.reconcile.enabled=true} 才装配）：
 * 它是全表扫描，不该在每个开发环境里跑。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.point.reconcile", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(PointReconcileProperties.class)
public class PointReconcileConfiguration {

    @Bean
    public PointReconciler pointReconciler(PointReconcileRepository repository, MeterRegistry meterRegistry,
                                           PointReconcileProperties properties) {
        return new PointReconciler(repository, meterRegistry, properties.getMaxMismatch());
    }

    @Bean
    public PointReconcileScheduler pointReconcileScheduler(PointReconciler reconciler,
                                                           PointReconcileProperties properties) {
        return new PointReconcileScheduler(reconciler, properties.getInterval());
    }
}
