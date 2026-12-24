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
 * 调整凭据归档默认关闭（{@code athena.stock.adjust-archive.enabled=true} 才装配）：
 * 它会删掉盘点凭据，删早了等于把「那天为什么动过数」一起删掉，必须显式打开。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.stock.adjust-archive", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(StockAdjustArchiveProperties.class)
public class StockAdjustArchiveConfiguration {

    @Bean
    public StockAdjustArchiveMetrics stockAdjustArchiveMetrics(MeterRegistry meterRegistry) {
        return new StockAdjustArchiveMetrics(meterRegistry);
    }

    @Bean
    public StockAdjustArchiver stockAdjustArchiver(JdbcTemplate jdbcTemplate,
                                                   StockAdjustArchiveProperties properties,
                                                   StockAdjustArchiveMetrics metrics) {
        return new StockAdjustArchiver(jdbcTemplate, properties.getBatchSize(), properties.getMaxBatches(),
                metrics);
    }

    @Bean
    public StockAdjustArchiveScheduler stockAdjustArchiveScheduler(StockAdjustArchiver archiver,
                                                                   StockAdjustArchiveMetrics metrics,
                                                                   StockAdjustArchiveProperties properties) {
        return new StockAdjustArchiveScheduler(archiver, metrics, properties.getRetention(),
                properties.getInterval());
    }

    /**
     * 管理端点：默认关闭，要显式打开 {@code athena.stock.adjust-archive.admin.enabled}，
     * 并把 {@code stock-adjust-archive} 加进 {@code management.endpoints.web.exposure.include}。
     * <p>
     * {@code @ConditionalOnClass} 用类名判断：没装 actuator 的场景不会因为引用了
     * {@link StockAdjustArchiveEndpoint} 而启动失败。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    @ConditionalOnProperty(prefix = "athena.stock.adjust-archive.admin", name = "enabled", havingValue = "true")
    static class StockAdjustArchiveAdminConfiguration {

        @Bean
        @ConditionalOnMissingBean
        StockAdjustArchiveEndpoint stockAdjustArchiveEndpoint(StockAdjustArchiveScheduler scheduler,
                                                             StockAdjustArchiveMetrics metrics,
                                                             StockAdjustArchiveProperties properties) {
            return new StockAdjustArchiveEndpoint(scheduler, metrics, properties);
        }
    }
}
