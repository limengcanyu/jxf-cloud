package com.spring.cloud.stock.service.reconcile;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 对账装配。
 *
 * <p>对账器、轮次缓存、执行器始终装配——{@code GET /stock/reconciler} 是运维排查最常用的入口，
 * 不该因为定时器关着就用不了；只有定时器受 {@code athena.stock.reconcile.enabled} 控制
 * （它是全表扫描，不该在每个开发环境里跑）。这与积分对账不同：那边没有端点，整体跟着开关走。</p>
 *
 * <p>执行器（{@link StockReconcileRunner}）与定时器分开装配是有意的：锁要在 {@code enabled=false}
 * 时也存在，否则端点现查与定时器就没有共同的串行点（见 stock-reconciler-last-round.md 第 7 节）。</p>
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
    public StockReconcileRounds stockReconcileRounds() {
        return new StockReconcileRounds();
    }

    @Bean
    public StockReconcileRunner stockReconcileRunner(StockReconciler reconciler, StockReconcileRounds rounds) {
        return new StockReconcileRunner(reconciler, rounds);
    }

    @Bean
    @ConditionalOnProperty(prefix = "athena.stock.reconcile", name = "enabled", havingValue = "true")
    public StockReconcileScheduler stockReconcileScheduler(StockReconcileRunner runner,
                                                           StockReconcileProperties properties) {
        return new StockReconcileScheduler(runner, properties.getInterval());
    }
}
