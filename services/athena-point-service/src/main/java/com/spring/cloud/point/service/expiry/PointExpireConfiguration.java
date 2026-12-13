package com.spring.cloud.point.service.expiry;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 过期任务默认关闭（{@code athena.point.expiry.enabled=true} 才装配）：它会改余额，
 * 必须显式打开并先完成批次回填。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.point.expiry", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(PointExpireProperties.class)
public class PointExpireConfiguration {

    @Bean
    public PointExpirer pointExpirer(PointExpireRepository repository,
                                     PlatformTransactionManager transactionManager,
                                     MeterRegistry meterRegistry, PointExpireProperties properties) {
        return new PointExpirer(repository, transactionManager, meterRegistry, properties.getBatchSize());
    }

    @Bean
    public PointExpireMetrics pointExpireMetrics(MeterRegistry meterRegistry) {
        return new PointExpireMetrics(meterRegistry);
    }

    @Bean
    public PointExpireScheduler pointExpireScheduler(PointExpirer expirer, PointExpireMetrics metrics,
                                                     PointExpireProperties properties) {
        return new PointExpireScheduler(expirer, metrics, properties.getInterval());
    }
}
