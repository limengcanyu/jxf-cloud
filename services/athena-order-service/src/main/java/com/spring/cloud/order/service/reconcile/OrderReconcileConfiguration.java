package com.spring.cloud.order.service.reconcile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.spring.cloud.order.service.feign.StockFeignClient;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 履约对账装配。
 *
 * <p>对账器本身始终装配——{@code GET /order/reconciler} 是排查「这笔单扣了没有」最直接的入口，
 * 不该因为定时器关着就用不了；只有定时器受 {@code athena.order.reconcile.enabled} 控制
 * （它要调库存服务，不该在每个开发环境里定时打）。</p>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OrderReconcileProperties.class)
public class OrderReconcileConfiguration {

    /**
     * 最近几轮的结论。始终装配：端点默认读它，定时器关着也要能读到「上次跑成了没有」。
     */
    @Bean
    public OrderReconcileRounds orderReconcileRounds() {
        return new OrderReconcileRounds();
    }

    /**
     * 扫表游标。始终装配：定时器与端点共用同一个，端点才能报出「下一轮从哪开始」。
     */
    @Bean
    public OrderReconcileSweep orderReconcileSweep() {
        return new OrderReconcileSweep();
    }

    @Bean
    public OrderReconcileRepository orderReconcileRepository(JdbcTemplate jdbcTemplate) {
        return new OrderReconcileRepository(jdbcTemplate);
    }

    @Bean
    public OrderReconciler orderReconciler(OrderReconcileRepository repository, StockFeignClient stockFeignClient,
                                           ObjectMapper objectMapper, MeterRegistry meterRegistry,
                                           OrderReconcileProperties properties) {
        return new OrderReconciler(repository, stockFeignClient, objectMapper, meterRegistry,
                properties.getBatchSize(), properties.getMaxMismatch());
    }

    /**
     * 单张单的扣减结论。始终装配：客服问「这单扣了没」不该受定时器开关影响。
     */
    @Bean
    public OrderDeductChecker orderDeductChecker(OrderReconcileRepository repository,
                                                  StockFeignClient stockFeignClient, ObjectMapper objectMapper) {
        return new OrderDeductChecker(repository, stockFeignClient, objectMapper);
    }

    @Bean
    @ConditionalOnProperty(prefix = "athena.order.reconcile", name = "enabled", havingValue = "true")
    public OrderReconcileScheduler orderReconcileScheduler(OrderReconciler reconciler,
                                                           OrderReconcileRounds rounds,
                                                           OrderReconcileSweep sweep,
                                                           OrderReconcileProperties properties) {
        return new OrderReconcileScheduler(reconciler, rounds, sweep, properties.getInterval(),
                properties.getLimit());
    }
}
