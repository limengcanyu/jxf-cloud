package com.spring.cloud.stock.service.archive;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 归档默认关闭（{@code athena.stock.deduct-archive.enabled=true} 才装配）：
 * 它会删掉幂等键，删早了会让迟到的重试重复扣减，必须显式打开。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.stock.deduct-archive", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(StockDeductArchiveProperties.class)
public class StockDeductArchiveConfiguration {

    @Bean
    public StockDeductArchiveMetrics stockDeductArchiveMetrics(MeterRegistry meterRegistry) {
        return new StockDeductArchiveMetrics(meterRegistry);
    }

    @Bean
    public StockDeductArchiver stockDeductArchiver(JdbcTemplate jdbcTemplate,
                                                   StockDeductArchiveProperties properties,
                                                   StockDeductArchiveMetrics metrics) {
        return new StockDeductArchiver(jdbcTemplate, properties.getBatchSize(), properties.getMaxBatches(),
                metrics);
    }

    @Bean
    public StockDeductArchiveScheduler stockDeductArchiveScheduler(StockDeductArchiver archiver,
                                                                   StockDeductArchiveMetrics metrics,
                                                                   StockDeductArchiveProperties properties) {
        return new StockDeductArchiveScheduler(archiver, metrics, properties.getRetention(),
                properties.getInterval());
    }

    /**
     * 管理端点：默认关闭，要显式打开 {@code athena.stock.deduct-archive.admin.enabled}，
     * 并把 {@code stock-deduct-archive} 加进 {@code management.endpoints.web.exposure.include}。
     * <p>
     * {@code @ConditionalOnClass} 用类名判断：没装 actuator 的场景不会因为引用了
     * {@link StockDeductArchiveEndpoint} 而启动失败。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    @ConditionalOnProperty(prefix = "athena.stock.deduct-archive.admin", name = "enabled", havingValue = "true")
    static class StockDeductArchiveAdminConfiguration {

        @Bean
        @ConditionalOnMissingBean
        StockDeductArchiveEndpoint stockDeductArchiveEndpoint(StockDeductArchiveScheduler scheduler,
                                                              StockDeductArchiveMetrics metrics,
                                                              StockDeductArchiveProperties properties) {
            return new StockDeductArchiveEndpoint(scheduler, metrics, properties);
        }
    }
}
