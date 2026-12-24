package com.spring.cloud.stock.service.archive;

import com.spring.cloud.stock.service.reconcile.StockReconcileRounds;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 账本归档默认关闭（{@code athena.stock.ledger-archive.enabled=true} 才装配）：
 * 它会删旧账，虽然每个商品恒留末笔，仍然是删数据，必须显式打开。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.stock.ledger-archive", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(StockLedgerArchiveProperties.class)
public class StockLedgerArchiveConfiguration {

    @Bean
    public StockLedgerArchiveMetrics stockLedgerArchiveMetrics(MeterRegistry meterRegistry) {
        return new StockLedgerArchiveMetrics(meterRegistry);
    }

    @Bean
    public StockLedgerArchiver stockLedgerArchiver(JdbcTemplate jdbcTemplate,
                                                   StockLedgerArchiveProperties properties,
                                                   StockLedgerArchiveMetrics metrics,
                                                   StockReconcileRounds rounds) {
        return new StockLedgerArchiver(jdbcTemplate, properties.getBatchSize(), properties.getMaxBatches(),
                metrics, rounds);
    }

    @Bean
    public StockLedgerArchiveScheduler stockLedgerArchiveScheduler(StockLedgerArchiver archiver,
                                                                   StockLedgerArchiveMetrics metrics,
                                                                   StockLedgerArchiveProperties properties) {
        return new StockLedgerArchiveScheduler(archiver, metrics, properties.getRetention(),
                properties.getInterval());
    }

    /**
     * 管理端点：默认关闭，要显式打开 {@code athena.stock.ledger-archive.admin.enabled}，
     * 并把 {@code stock-ledger-archive} 加进 {@code management.endpoints.web.exposure.include}。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    @ConditionalOnProperty(prefix = "athena.stock.ledger-archive.admin", name = "enabled", havingValue = "true")
    static class StockLedgerArchiveAdminConfiguration {

        @Bean
        @ConditionalOnMissingBean
        StockLedgerArchiveEndpoint stockLedgerArchiveEndpoint(StockLedgerArchiveScheduler scheduler,
                                                             StockLedgerArchiveMetrics metrics,
                                                             StockLedgerArchiveProperties properties) {
            return new StockLedgerArchiveEndpoint(scheduler, metrics, properties);
        }
    }
}
