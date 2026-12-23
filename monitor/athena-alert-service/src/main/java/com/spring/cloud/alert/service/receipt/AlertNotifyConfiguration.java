package com.spring.cloud.alert.service.receipt;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 出站通知的装配。开关关着也装配（只是不发），这样 {@code athena.alert.notify{result=skipped}}
 * 能把「有多少告警没被推出去」如实记下来。
 *
 * <p>{@code AlertNotifyProperties.Webhook} / {@code Retry} 是配置对象的内部类，不是独立 bean，
 * 所以带它们的组件都在这里手工 new，而不是靠构造器注入。</p>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AlertNotifyProperties.class)
public class AlertNotifyConfiguration {

    @Bean
    public AlertWebhookNotifier alertWebhookNotifier(AlertNotifyProperties properties, AlertReceiptMetrics metrics,
                                                     AlertNotifyRetryRepository retryRepository) {
        return new AlertWebhookNotifier(properties.getWebhook(), properties.getRetry(), metrics, retryRepository);
    }

    @Bean
    public AlertNotifyRetryService alertNotifyRetryService(AlertNotifyRetryRepository repository,
                                                           AlertWebhookNotifier notifier,
                                                           AlertReceiptMetrics metrics,
                                                           AlertNotifyProperties properties,
                                                           MeterRegistry registry) {
        return new AlertNotifyRetryService(repository, notifier, metrics, properties.getRetry(), registry);
    }

    /**
     * 重投定时器。{@code retry.enabled=false} 时也装配，但每轮直接跳过——
     * 这样 {@code /alert/notify/retries/summary} 与手动触发端点在关掉重投后仍然可用（读数全是 0）。
     */
    @Bean
    public AlertNotifyRetryScheduler alertNotifyRetryScheduler(AlertNotifyRetryService service,
                                                               AlertNotifyProperties properties) {
        return new AlertNotifyRetryScheduler(service, properties.getRetry().getInterval());
    }

    @Bean
    public AlertNotifyRetryArchiver alertNotifyRetryArchiver(org.springframework.jdbc.core.JdbcTemplate jdbcTemplate,
                                                             AlertReceiptMetrics metrics,
                                                             AlertNotifyProperties properties) {
        AlertNotifyProperties.Archive archive = properties.getRetry().getArchive();
        return new AlertNotifyRetryArchiver(jdbcTemplate, archive.getBatchSize(), archive.getMaxBatches(), metrics);
    }

    /**
     * 死信清理定时器。与重投定时器并列，但周期差一个量级（1h vs 15s），所以不复用那一轮。
     */
    @Bean
    public AlertNotifyRetryArchiveScheduler alertNotifyRetryArchiveScheduler(AlertNotifyRetryArchiver archiver,
                                                                           AlertReceiptMetrics metrics,
                                                                           AlertNotifyProperties properties) {
        AlertNotifyProperties.Archive archive = properties.getRetry().getArchive();
        return new AlertNotifyRetryArchiveScheduler(archiver, metrics, archive.getRetention(),
                archive.getInterval(), archive.isEnabled());
    }
}
