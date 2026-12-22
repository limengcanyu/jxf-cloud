package com.spring.cloud.point.service.conflict;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 归档默认关闭（{@code athena.point.conflict-archive.enabled=true} 才装配）：
 * 它会删掉追溯证据，必须显式打开。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "athena.point.conflict-archive", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(PointConflictArchiveProperties.class)
public class PointConflictArchiveConfiguration {

    @Bean
    public PointConflictArchiveMetrics pointConflictArchiveMetrics(MeterRegistry meterRegistry) {
        return new PointConflictArchiveMetrics(meterRegistry);
    }

    @Bean
    public PointConflictArchiver pointConflictArchiver(JdbcTemplate jdbcTemplate,
                                                       PointConflictArchiveProperties properties,
                                                       PointConflictArchiveMetrics metrics) {
        return new PointConflictArchiver(jdbcTemplate, properties.getBatchSize(), properties.getMaxBatches(),
                metrics);
    }

    @Bean
    public PointConflictArchiveScheduler pointConflictArchiveScheduler(PointConflictArchiver archiver,
                                                                       PointConflictArchiveMetrics metrics,
                                                                       PointConflictArchiveProperties properties) {
        return new PointConflictArchiveScheduler(archiver, metrics, properties.getRetention(),
                properties.getInterval());
    }

    /**
     * 管理端点：默认关闭，要显式打开 {@code athena.point.conflict-archive.admin.enabled}，
     * 并把 {@code point-conflict-archive} 加进 {@code management.endpoints.web.exposure.include}。
     * <p>
     * {@code @ConditionalOnClass} 用类名判断：没装 actuator 的场景不会因为引用了端点类而启动失败。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    @ConditionalOnProperty(prefix = "athena.point.conflict-archive.admin", name = "enabled", havingValue = "true")
    static class PointConflictArchiveAdminConfiguration {

        @Bean
        @ConditionalOnMissingBean
        PointConflictArchiveEndpoint pointConflictArchiveEndpoint(PointConflictArchiveScheduler scheduler,
                                                                 PointConflictArchiveMetrics metrics,
                                                                 PointConflictArchiveProperties properties) {
            return new PointConflictArchiveEndpoint(scheduler, metrics, properties);
        }
    }
}
