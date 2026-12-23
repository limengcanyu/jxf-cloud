package com.spring.cloud.stock.service.reconcile;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 对账装配。
 *
 * <p>对账器本身始终装配——{@code GET /stock/reconciler} 是运维排查最常用的入口，
 * 不该因为定时器关着就用不了；只有定时器受 {@code athena.stock.reconcile.enabled} 控制
 * （它是全表扫描，不该在每个开发环境里跑）。这与积分对账不同：那边没有端点，整体跟着开关走。</p>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(StockReconcileProperties.class)
public class StockReconcileConfiguration {

    @Bean
    public StockReconciler stockReconciler(StockReconcileRepository repository, MeterRegistry meterRegistry,
                                           StockReconcileProperties properties) {
        return new StockReconciler(repository, meterRegistry, properties.getMaxMismatch());
    }

    @Bean
    @ConditionalOnProperty(prefix = "athena.stock.reconcile", name = "enabled", havingValue = "true")
    public StockReconcileScheduler stockReconcileScheduler(StockReconciler reconciler,
                                                           StockReconcileProperties properties) {
        return new StockReconcileScheduler(reconciler, properties.getInterval());
    }
}
