package com.spring.cloud.common.message.config;

import com.spring.cloud.common.message.consumer.MessageDeduplicator;
import com.spring.cloud.common.message.consumer.ReliableMessageConsumer;
import com.spring.cloud.common.message.core.OutboxDispatchScheduler;
import com.spring.cloud.common.message.core.OutboxDispatcher;
import com.spring.cloud.common.message.core.OutboxMessagePublisher;
import com.spring.cloud.common.message.store.OutboxStore;
import com.spring.cloud.common.message.transport.LoggingMessageSender;
import com.spring.cloud.common.message.transport.MessageSender;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 装配测试：有 JdbcTemplate 才装配，关掉开关一个 Bean 都不留。
 */
class ReliableMessageAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ReliableMessageAutoConfiguration.class))
            .withBean(DataSource.class, () -> mock(DataSource.class))
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

    @Test
    @DisplayName("有数据源时装配完整链路")
    void assemblesAllBeans() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(OutboxStore.class);
            assertThat(context).hasSingleBean(MessageSender.class);
            assertThat(context.getBean(MessageSender.class)).isInstanceOf(LoggingMessageSender.class);
            assertThat(context).hasSingleBean(OutboxMessagePublisher.class);
            assertThat(context).hasSingleBean(OutboxDispatcher.class);
            assertThat(context).hasSingleBean(OutboxDispatchScheduler.class);
            assertThat(context).hasSingleBean(MessageDeduplicator.class);
            assertThat(context).hasSingleBean(ReliableMessageConsumer.class);
        });
    }

    @Test
    @DisplayName("enabled=false 时不做任何装配")
    void disabledByProperty() {
        runner.withPropertyValues("athena.reliable-message.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(OutboxStore.class);
            assertThat(context).doesNotHaveBean(OutboxDispatcher.class);
            assertThat(context).doesNotHaveBean(MessageDeduplicator.class);
        });
    }

    @Test
    @DisplayName("dispatch-enabled=false 时不起投递定时器，消费链路照常")
    void dispatchCanBeDisabled() {
        runner.withPropertyValues("athena.reliable-message.dispatch-enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(OutboxDispatchScheduler.class);
            assertThat(context).hasSingleBean(OutboxDispatcher.class);
            assertThat(context).hasSingleBean(ReliableMessageConsumer.class);
        });
    }

    @Test
    @DisplayName("没有 JdbcTemplate 时不装配，避免把没有数据库的服务拖垮")
    void requiresJdbcTemplate() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ReliableMessageAutoConfiguration.class))
                .run(context -> assertThat(context).doesNotHaveBean(OutboxStore.class));
    }

    @Test
    @DisplayName("自定义 MessageSender 与表名优先于默认实现")
    void customBeansWin() {
        runner.withBean(MessageSender.class, () -> message -> {
        }).withPropertyValues("athena.reliable-message.outbox-table=biz_outbox").run(context -> {
            assertThat(context.getBean(MessageSender.class)).isNotInstanceOf(LoggingMessageSender.class);
            assertThat(context.getBean(ReliableMessageProperties.class).getOutboxTable()).isEqualTo("biz_outbox");
        });
    }
}
