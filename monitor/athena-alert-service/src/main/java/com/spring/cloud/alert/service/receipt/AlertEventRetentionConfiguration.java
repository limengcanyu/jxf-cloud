package com.spring.cloud.alert.service.receipt;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 告警事件留存的装配。开关关着也装配（只是定时器每轮直接跳过），
 * 这样 {@code GET /alert/events/retention} 与手动 {@code POST /alert/events/purge} 在关闭自动清理后仍然可用。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AlertEventRetentionProperties.class)
public class AlertEventRetentionConfiguration {

    @Bean
    public AlertEventRetentionService alertEventRetentionService(JdbcTemplate jdbcTemplate,
                                                                AlertReceiptMetrics metrics,
                                                                AlertEventRetentionProperties properties) {
        return new AlertEventRetentionService(jdbcTemplate, properties.getDays(), properties.getBatchSize(),
                properties.getMaxBatches(), metrics);
    }

    @Bean
    public AlertEventRetentionScheduler alertEventRetentionScheduler(AlertEventRetentionService service,
                                                                   AlertReceiptMetrics metrics,
                                                                   AlertEventRetentionProperties properties) {
        return new AlertEventRetentionScheduler(service, metrics, properties.getDays(), properties.getInterval(),
                properties.isEnabled());
    }

    @Bean
    public AlertEventRetentionController alertEventRetentionController(AlertEventRetentionService service,
                                                                     AlertEventRetentionScheduler scheduler) {
        return new AlertEventRetentionController(service, scheduler);
    }
}
