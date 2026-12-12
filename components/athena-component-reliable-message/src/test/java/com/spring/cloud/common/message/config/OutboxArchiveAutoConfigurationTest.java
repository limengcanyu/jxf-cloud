package com.spring.cloud.common.message.config;

import com.spring.cloud.common.message.archive.OutboxArchiveScheduler;
import com.spring.cloud.common.message.archive.OutboxArchiver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * outbox 表归档默认关闭：装上组件不等于同意删投递记录。
 */
class OutboxArchiveAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ReliableMessageAutoConfiguration.class))
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
            .withPropertyValues("athena.reliable-message.dispatch-interval=1h");

    @Test
    @DisplayName("默认不装配归档器与调度器")
    void disabledByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(OutboxArchiver.class);
            assertThat(context).doesNotHaveBean(OutboxArchiveScheduler.class);
        });
    }

    @Test
    @DisplayName("显式打开后装配，且配置项正确绑定")
    void enabledByProperty() {
        runner.withPropertyValues("athena.reliable-message.outbox-archive.enabled=true",
                        "athena.reliable-message.outbox-archive.retention=7d",
                        "athena.reliable-message.outbox-archive.interval=30m",
                        "athena.reliable-message.outbox-archive.batch-limit=50",
                        "athena.reliable-message.outbox-archive.max-batches=10")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(OutboxArchiver.class);
                    assertThat(context).hasSingleBean(OutboxArchiveScheduler.class);
                    ReliableMessageProperties.OutboxArchive archive = context.getBean(ReliableMessageProperties.class)
                            .getOutboxArchive();
                    assertThat(archive.getRetention()).isEqualTo(Duration.ofDays(7));
                    assertThat(archive.getInterval()).isEqualTo(Duration.ofMinutes(30));
                    assertThat(archive.getBatchLimit()).isEqualTo(50);
                    assertThat(archive.getMaxBatches()).isEqualTo(10);
                });
    }
}
