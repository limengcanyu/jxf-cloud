package com.spring.cloud.common.message.config;

import com.spring.cloud.common.message.admin.OutboxAdminEndpoint;
import com.spring.cloud.common.message.consumer.ConsumedMessageArchiveScheduler;
import com.spring.cloud.common.message.consumer.ConsumedMessageArchiver;
import com.spring.cloud.common.message.consumer.JdbcMessageDeduplicator;
import com.spring.cloud.common.message.consumer.MessageDeduplicator;
import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.core.OutboxDispatchScheduler;
import com.spring.cloud.common.message.core.OutboxDispatcher;
import com.spring.cloud.common.message.core.OutboxMessagePublisher;
import com.spring.cloud.common.message.metrics.OutboxMetrics;
import com.spring.cloud.common.message.store.JdbcOutboxStore;
import com.spring.cloud.common.message.store.OutboxStore;
import com.spring.cloud.common.message.transport.LoggingMessageSender;
import com.spring.cloud.common.message.transport.MessageSender;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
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

        @Bean
        @ConditionalOnMissingBean
        OutboxAdminEndpoint outboxAdminEndpoint(OutboxStore outboxStore, ReliableMessageProperties properties) {
            return new OutboxAdminEndpoint(outboxStore, properties);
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
