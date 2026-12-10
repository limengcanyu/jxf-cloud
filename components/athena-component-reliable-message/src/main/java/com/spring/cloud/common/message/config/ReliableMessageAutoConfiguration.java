package com.spring.cloud.common.message.config;

import com.spring.cloud.common.message.consumer.JdbcMessageDeduplicator;
import com.spring.cloud.common.message.consumer.MessageDeduplicator;
import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.core.OutboxDispatchScheduler;
import com.spring.cloud.common.message.core.OutboxDispatcher;
import com.spring.cloud.common.message.core.OutboxMessagePublisher;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.net.InetAddress;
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

    @Bean
    @ConditionalOnMissingBean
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
