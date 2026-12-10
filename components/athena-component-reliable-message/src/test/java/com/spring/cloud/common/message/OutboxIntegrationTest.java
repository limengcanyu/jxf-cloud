package com.spring.cloud.common.message;

import com.spring.cloud.common.message.config.ReliableMessageAutoConfiguration;
import com.spring.cloud.common.message.core.DispatchResult;
import com.spring.cloud.common.message.core.OutboxDispatcher;
import com.spring.cloud.common.message.core.OutboxMessagePublisher;
import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.store.OutboxStore;
import com.spring.cloud.common.message.transport.MessageSender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 全链路集成测试：真实 MySQL 容器 + 真实自动装配，覆盖「写入 → 扫描 → 投递 → 标记」。
 */
class OutboxIntegrationTest {

    private final List<String> delivered = new ArrayList<>();

    private final List<String> failingTopics = new ArrayList<>();

    private JdbcTemplate jdbcTemplate;

    private ApplicationContextRunner runner;

    @BeforeEach
    void setUp() {
        javax.sql.DataSource dataSource = MySqlOutboxSupport.dataSource();
        jdbcTemplate = MySqlOutboxSupport.jdbcTemplate(dataSource);
        MySqlOutboxSupport.clean(jdbcTemplate);
        delivered.clear();
        failingTopics.clear();
        runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ReliableMessageAutoConfiguration.class))
                .withBean(javax.sql.DataSource.class, () -> dataSource)
                .withBean(JdbcTemplate.class, () -> jdbcTemplate)
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
                .withBean(MessageSender.class, () -> message -> {
                    if (failingTopics.contains(message.topic())) {
                        throw new IllegalStateException("MQ 不可用");
                    }
                    delivered.add(message.messageId());
                });
    }

    @Test
    @DisplayName("发布 → 投递 → 状态置 SENT")
    void publishThenDispatch() {
        runner.run(context -> {
            OutboxMessagePublisher publisher = context.getBean(OutboxMessagePublisher.class);
            OutboxDispatcher dispatcher = context.getBean(OutboxDispatcher.class);
            OutboxStore store = context.getBean(OutboxStore.class);

            String messageId = publisher.publish("athena-order-created", "{\"orderId\":\"A001\"}");
            assertThat(store.findByMessageId(messageId).orElseThrow().status()).isEqualTo(OutboxStatus.PENDING);

            DispatchResult result = dispatcher.dispatchOnce();

            assertThat(result).isEqualTo(new DispatchResult(1, 1, 0, 0));
            assertThat(delivered).containsExactly(messageId);
            assertThat(store.findByMessageId(messageId).orElseThrow().status()).isEqualTo(OutboxStatus.SENT);
        });
    }

    @Test
    @DisplayName("第一次投递失败，第二次扫描重投成功")
    void retryThenDeliver() {
        failingTopics.add("athena-point-changed");
        runner.withPropertyValues("athena.reliable-message.initial-backoff=0s").run(context -> {
            OutboxMessagePublisher publisher = context.getBean(OutboxMessagePublisher.class);
            OutboxDispatcher dispatcher = context.getBean(OutboxDispatcher.class);
            OutboxStore store = context.getBean(OutboxStore.class);

            String messageId = publisher.publish("athena-point-changed", "{}");
            assertThat(dispatcher.dispatchOnce()).isEqualTo(new DispatchResult(1, 0, 1, 0));
            assertThat(store.findByMessageId(messageId).orElseThrow().retryCount()).isEqualTo(1);

            failingTopics.clear();
            assertThat(dispatcher.dispatchOnce()).isEqualTo(new DispatchResult(1, 1, 0, 0));
            assertThat(delivered).containsExactly(messageId);
        });
    }

    @Test
    @DisplayName("业务事务回滚时，outbox 记录一起消失")
    void rollbackDropsMessage() {
        runner.run(context -> {
            OutboxMessagePublisher publisher = context.getBean(OutboxMessagePublisher.class);
            PlatformTransactionManager transactionManager = context.getBean(PlatformTransactionManager.class);

            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                publisher.publish("athena-order-created", "{}");
                status.setRollbackOnly();
            });

            Integer rows = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM athena_outbox_message", Integer.class);
            assertThat(rows).isZero();
        });
    }
}
