package com.spring.cloud.alert.service.receipt;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 出站通知的装配。开关关着也装配（只是不发），这样 {@code athena.alert.notify{result=skipped}}
 * 能把「有多少告警没被推出去」如实记下来。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AlertNotifyProperties.class)
public class AlertNotifyConfiguration {

    @Bean
    public AlertWebhookNotifier alertWebhookNotifier(AlertNotifyProperties properties, AlertReceiptMetrics metrics) {
        return new AlertWebhookNotifier(properties.getWebhook(), metrics);
    }
}
