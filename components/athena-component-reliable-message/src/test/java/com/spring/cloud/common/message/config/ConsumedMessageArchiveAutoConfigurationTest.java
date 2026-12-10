package com.spring.cloud.common.message.config;

import com.spring.cloud.common.message.consumer.ConsumedMessageArchiveScheduler;
import com.spring.cloud.common.message.consumer.ConsumedMessageArchiver;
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
 * 归档默认关闭：装上组件不等于同意删数据。
 */
class ConsumedMessageArchiveAutoConfigurationTest {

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
            assertThat(context).doesNotHaveBean(ConsumedMessageArchiver.class);
            assertThat(context).doesNotHaveBean(ConsumedMessageArchiveScheduler.class);
        });
    }

    @Test
    @DisplayName("显式打开后装配，且配置项正确绑定")
    void enabledByProperty() {
        runner.withPropertyValues("athena.reliable-message.archive.enabled=true",
                        "athena.reliable-message.archive.retention=3d",
                        "athena.reliable-message.archive.interval=30m",
                        "athena.reliable-message.archive.batch-limit=50",
                        "athena.reliable-message.archive.max-batches=10")
                .run(context -> {
                    assertThat(context).hasSingleBean(ConsumedMessageArchiver.class);
                    assertThat(context).hasSingleBean(ConsumedMessageArchiveScheduler.class);
                    ReliableMessageProperties.Archive archive = context.getBean(ReliableMessageProperties.class)
                            .getArchive();
                    assertThat(archive.getRetention()).isEqualTo(Duration.ofDays(3));
                    assertThat(archive.getInterval()).isEqualTo(Duration.ofMinutes(30));
                    assertThat(archive.getBatchLimit()).isEqualTo(50);
                    assertThat(archive.getMaxBatches()).isEqualTo(10);
                });
    }
}
