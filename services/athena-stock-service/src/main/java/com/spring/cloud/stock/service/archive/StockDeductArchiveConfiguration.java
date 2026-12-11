package com.spring.cloud.stock.service.archive;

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
    public StockDeductArchiver stockDeductArchiver(JdbcTemplate jdbcTemplate,
                                                   StockDeductArchiveProperties properties) {
        return new StockDeductArchiver(jdbcTemplate, properties.getBatchSize(), properties.getMaxBatches());
    }

    @Bean
    public StockDeductArchiveScheduler stockDeductArchiveScheduler(StockDeductArchiver archiver,
                                                                   StockDeductArchiveProperties properties) {
        return new StockDeductArchiveScheduler(archiver, properties.getRetention(), properties.getInterval());
    }
}
