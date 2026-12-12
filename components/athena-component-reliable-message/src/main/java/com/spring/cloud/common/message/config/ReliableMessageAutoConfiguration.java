package com.spring.cloud.common.message.config;

import com.spring.cloud.common.message.admin.OutboxAdminEndpoint;
import com.spring.cloud.common.message.archive.OutboxArchiveMetrics;
import com.spring.cloud.common.message.archive.OutboxArchiveMetricsBinder;
import com.spring.cloud.common.message.archive.OutboxArchiveScheduler;
import com.spring.cloud.common.message.archive.OutboxArchiver;
import com.spring.cloud.common.message.consumer.ConsumedMessageArchiveScheduler;
import com.spring.cloud.common.message.consumer.ConsumedMessageArchiver;
import com.spring.cloud.common.message.consumer.JdbcMessageDeduplicator;
import com.spring.cloud.common.message.consumer.MessageDeduplicator;
import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.core.OutboxDispatchScheduler;
import com.spring.cloud.common.message.core.OutboxDispatcher;
import com.spring.cloud.common.message.core.OutboxMessagePublisher;
import com.spring.cloud.common.message.metrics.OutboxMetrics;
import com.spring.cloud.common.message.patrol.OutboxPatrol;
import com.spring.cloud.common.message.patrol.OutboxPatrolMetrics;
import com.spring.cloud.common.message.patrol.OutboxPatrolScheduler;
import com.spring.cloud.common.message.store.JdbcOutboxStore;
import com.spring.cloud.common.message.store.OutboxStore;
import com.spring.cloud.common.message.transport.LoggingMessageSender;
import com.spring.cloud.common.message.transport.MessageSender;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.net.InetAddress;
import java.time.Duration;
import java.util.UUID;

/**
 * 可靠消息自动装配：有 DataSource 就生效，不需要 Redis 或任何 MQ 客户端。
 */
@Slf4j
@AutoConfiguration(after = JdbcTemplateAutoConfiguration.class)
@ConditionalOnClass({JdbcTemplate.class, DataSource.class})
@ConditionalOnBean(JdbcTemplate.class)
@ConditionalOnProperty(prefix = "athena.reliable-message", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(ReliableMessageProperties.class)
public class ReliableMessageAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public OutboxStore outboxStore(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
                                   ReliableMessageProperties properties) {
        return new JdbcOutboxStore(jdbcTemplate, new TransactionTemplate(transactionManager),
                properties.getOutboxTable());
    }

    /**
     * 默认投递实现只记日志；服务侧提供 {@link MessageSender} 即覆盖。
     */
    @Bean
    @ConditionalOnMissingBean
    public MessageSender messageSender() {
        return new LoggingMessageSender();
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxMessagePublisher outboxMessagePublisher(OutboxStore outboxStore) {
        return new OutboxMessagePublisher(outboxStore);
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxDispatcher outboxDispatcher(OutboxStore outboxStore, MessageSender messageSender,
                                             ReliableMessageProperties properties) {
        String instanceId = resolveInstanceId(properties);
        log.info("可靠消息实例标识：{}", instanceId);
        return new OutboxDispatcher(outboxStore, messageSender, properties, instanceId);
    }

    /**
     * 只消费不发消息的服务把 {@code athena.reliable-message.dispatch-enabled} 置 false，
     * 否则会每轮空扫一遍 outbox 表。
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "athena.reliable-message", name = "dispatch-enabled", havingValue = "true",
            matchIfMissing = true)
    public OutboxDispatchScheduler outboxDispatchScheduler(OutboxDispatcher outboxDispatcher,
                                                           ReliableMessageProperties properties) {
        return new OutboxDispatchScheduler(outboxDispatcher, properties.getDispatchInterval().toMillis());
    }

    @Bean
    @ConditionalOnMissingBean
    public MessageDeduplicator messageDeduplicator(JdbcTemplate jdbcTemplate, ReliableMessageProperties properties) {
        return new JdbcMessageDeduplicator(jdbcTemplate, properties.getConsumedTable());
    }

    @Bean
    @ConditionalOnMissingBean
    public ReliableMessageConsumer reliableMessageConsumer(MessageDeduplicator messageDeduplicator) {
        return new ReliableMessageConsumer(messageDeduplicator);
    }

    /**
     * 死信管理端点：默认关闭，要显式打开 {@code athena.reliable-message.admin.enabled}。
     * <p>
     * {@code @ConditionalOnClass} 用类名判断，没装 actuator 的服务不会因为引用了
     * {@link OutboxAdminEndpoint} 而启动失败；至于有没有 web 容器暴露它，由 actuator 自己决定，
     * 组件不额外限定 Web 类型——本模块不依赖任何 web starter。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.endpoint.annotation.Endpoint")
    @ConditionalOnProperty(prefix = "athena.reliable-message.admin", name = "enabled", havingValue = "true")
    static class OutboxAdminConfiguration {

        /**
         * 巡检与归档读数用 {@link ObjectProvider} 取：两者都可以被关掉，
         * 直接注入会让「打开 admin、关掉巡检」的服务启动失败。
         */
        @Bean
        @ConditionalOnMissingBean
        OutboxAdminEndpoint outboxAdminEndpoint(OutboxStore outboxStore, ReliableMessageProperties properties,
                                                ObjectProvider<OutboxPatrolMetrics> patrolMetrics,
                                                ObjectProvider<OutboxArchiveMetrics> archiveMetrics) {
            return new OutboxAdminEndpoint(outboxStore, properties, patrolMetrics, archiveMetrics);
        }
    }

    /**
     * 消费去重表归档：默认关闭。打开会按 {@code retention} 删窗口外的行，删掉的键不再去重。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "athena.reliable-message.archive", name = "enabled", havingValue = "true")
    static class ConsumedMessageArchiveConfiguration {

        @Bean
        @ConditionalOnMissingBean
        ConsumedMessageArchiver consumedMessageArchiver(JdbcTemplate jdbcTemplate,
                                                        ReliableMessageProperties properties) {
            ReliableMessageProperties.Archive archive = properties.getArchive();
            return new ConsumedMessageArchiver(jdbcTemplate, properties.getConsumedTable(),
                    archive.getBatchLimit(), archive.getMaxBatches());
        }

        @Bean
        @ConditionalOnMissingBean
        ConsumedMessageArchiveScheduler consumedMessageArchiveScheduler(ConsumedMessageArchiver archiver,
                                                                        ReliableMessageProperties properties) {
            ReliableMessageProperties.Archive archive = properties.getArchive();
            return new ConsumedMessageArchiveScheduler(archiver, archive.getRetention(),
                    archive.getInterval().toMillis());
        }
    }

    /**
     * 补偿巡检：默认开启，只读。要关掉（例如只在部分服务上跑）用
     * {@code athena.reliable-message.patrol.enabled=false}。
     * <p>
     * classpath 没有 Micrometer 时整块不装配；有 Micrometer 但容器里没有 MeterRegistry
     * （例如只引了 micrometer-core、没开 metrics 自动装配）时降级为只写日志，不让启动失败。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    @ConditionalOnProperty(prefix = "athena.reliable-message.patrol", name = "enabled", havingValue = "true",
            matchIfMissing = true)
    static class OutboxPatrolConfiguration {

        @Bean
        @ConditionalOnMissingBean
        OutboxPatrolMetrics outboxPatrolMetrics(ObjectProvider<MeterRegistry> meterRegistries) {
            MeterRegistry registry = meterRegistries.getIfAvailable();
            if (registry == null) {
                log.warn("没有可用的 MeterRegistry，outbox 巡检降级为只写日志、不出指标");
            }
            return new OutboxPatrolMetrics(registry);
        }

        @Bean
        @ConditionalOnMissingBean
        OutboxPatrol outboxPatrol(OutboxStore outboxStore, OutboxPatrolMetrics metrics,
                                  ReliableMessageProperties properties) {
            ReliableMessageProperties.Patrol patrol = properties.getPatrol();
            return new OutboxPatrol(outboxStore, metrics, patrol.getPendingStale(), patrol.getSendingStale(),
                    properties.getMaxBackoff(), properties.getLockTimeout());
        }

        @Bean
        @ConditionalOnMissingBean
        OutboxPatrolScheduler outboxPatrolScheduler(OutboxPatrol patrol, OutboxPatrolMetrics metrics,
                                                    ReliableMessageProperties properties) {
            return new OutboxPatrolScheduler(patrol, metrics, properties.getPatrol().getInterval().toMillis());
        }
    }

    /**
     * outbox 表归档：默认关闭。只删已投递成功且超过保留窗口的 {@code SENT} 行，
     * {@code PENDING}/{@code SENDING}/{@code FAILED} 一律不碰。
     * <p>
     * 归档本身不依赖 Micrometer（没装指标库也照删），指标用 MeterBinder 单独绑定。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "athena.reliable-message.outbox-archive", name = "enabled",
            havingValue = "true")
    static class OutboxArchiveConfiguration {

        @Bean
        @ConditionalOnMissingBean
        OutboxArchiveMetrics outboxArchiveMetrics() {
            return new OutboxArchiveMetrics();
        }

        @Bean
        @ConditionalOnMissingBean
        OutboxArchiver outboxArchiver(JdbcTemplate jdbcTemplate, ReliableMessageProperties properties) {
            ReliableMessageProperties.OutboxArchive archive = properties.getOutboxArchive();
            return new OutboxArchiver(jdbcTemplate, properties.getOutboxTable(),
                    archive.getBatchLimit(), archive.getMaxBatches(), archive.getRetentionByTopic());
        }

        @Bean
        @ConditionalOnMissingBean
        OutboxArchiveScheduler outboxArchiveScheduler(OutboxArchiver archiver, OutboxArchiveMetrics metrics,
                                                      ReliableMessageProperties properties) {
            ReliableMessageProperties.OutboxArchive archive = properties.getOutboxArchive();
            return new OutboxArchiveScheduler(archiver, metrics, archive.getRetention(),
                    archive.getInterval().toMillis());
        }

        @Configuration(proxyBeanMethods = false)
        @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
        static class ArchiveMetricsBinding {

            @Bean
            @ConditionalOnMissingBean
            OutboxArchiveMetricsBinder outboxArchiveMetricsBinder(OutboxArchiveMetrics metrics) {
                return new OutboxArchiveMetricsBinder(metrics);
            }
        }
    }

    /**
     * 死信与积压指标：只要 classpath 有 Micrometer 就注册，不需要额外开关。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    static class OutboxMetricsConfiguration {

        @Bean
        @ConditionalOnMissingBean
        OutboxMetrics outboxMetrics(OutboxStore outboxStore) {
            return new OutboxMetrics(outboxStore, Duration.ofSeconds(5));
        }
    }

    private static String resolveInstanceId(ReliableMessageProperties properties) {
        if (StringUtils.hasText(properties.getInstanceId())) {
            return properties.getInstanceId();
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try {
            return InetAddress.getLocalHost().getHostName() + "-" + suffix;
        } catch (Exception e) {
            return "unknown-" + suffix;
        }
    }
}
