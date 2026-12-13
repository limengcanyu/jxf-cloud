package com.spring.cloud.order.service.archive;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 归档默认关闭（{@code athena.order.request-archive.enabled=true} 才装配）：
 * 它会删掉幂等键，删早了会让迟到的重发再下一单，必须显式打开。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.order.request-archive", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(OrderRequestArchiveProperties.class)
public class OrderRequestArchiveConfiguration {

    @Bean
    public OrderRequestArchiveMetrics orderRequestArchiveMetrics(MeterRegistry meterRegistry) {
        return new OrderRequestArchiveMetrics(meterRegistry);
    }

    @Bean
    public OrderRequestArchiver orderRequestArchiver(JdbcTemplate jdbcTemplate,
                                                     OrderRequestArchiveProperties properties,
                                                     OrderRequestArchiveMetrics metrics) {
        return new OrderRequestArchiver(jdbcTemplate, properties.getBatchSize(), properties.getMaxBatches(),
                metrics);
    }

    @Bean
    public OrderRequestArchiveScheduler orderRequestArchiveScheduler(OrderRequestArchiver archiver,
                                                                     OrderRequestArchiveMetrics metrics,
                                                                     OrderRequestArchiveProperties properties) {
        return new OrderRequestArchiveScheduler(archiver, metrics, properties.getRetention(),
                properties.getInterval());
    }

    /**
     * 管理端点：默认关闭，要显式打开 {@code athena.order.request-archive.admin.enabled}，
     * 并把 {@code order-request-archive} 加进 {@code management.endpoints.web.exposure.include}。
     * <p>
     * {@code @ConditionalOnClass} 用类名判断：没装 actuator 的场景不会因为引用了
     * {@link OrderRequestArchiveEndpoint} 而启动失败。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    @ConditionalOnProperty(prefix = "athena.order.request-archive.admin", name = "enabled", havingValue = "true")
    static class OrderRequestArchiveAdminConfiguration {

        @Bean
        @ConditionalOnMissingBean
        OrderRequestArchiveEndpoint orderRequestArchiveEndpoint(OrderRequestArchiveScheduler scheduler,
                                                                OrderRequestArchiveMetrics metrics,
                                                                OrderRequestArchiveProperties properties) {
            return new OrderRequestArchiveEndpoint(scheduler, metrics, properties);
        }
    }
}
