package com.spring.cloud.common.message.config;

import com.spring.cloud.common.message.admin.OutboxAdminEndpoint;
import com.spring.cloud.common.message.metrics.OutboxMetrics;
import com.spring.cloud.common.message.store.OutboxStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 管理端点与指标的装配条件：默认关、缺 actuator 静默跳过、装了就只装配一份。
 */
class ReliableMessageAdminAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ReliableMessageAutoConfiguration.class))
            .withBean(DataSource.class, () -> mock(DataSource.class))
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));

    @Test
    @DisplayName("默认不装配管理端点，组件装上不等于把入口打开")
    void adminDisabledByDefault() {
        runner.run(context -> assertThat(context).doesNotHaveBean(OutboxAdminEndpoint.class));
    }

    @Test
    @DisplayName("admin.enabled=true 时装配端点，存储与配置都能注入")
    void adminEnabledAssemblesEndpoint() {
        runner.withPropertyValues("athena.reliable-message.admin.enabled=true").run(context -> {
            assertThat(context).hasSingleBean(OutboxAdminEndpoint.class);
            assertThat(context.getBean(ReliableMessageProperties.class).getAdmin().isEnabled()).isTrue();
        });
    }

    @Test
    @DisplayName("classpath 没有 actuator 时静默跳过，不报错也不装配")
    void skipsWhenActuatorMissing() {
        runner.withPropertyValues("athena.reliable-message.admin.enabled=true")
                .withClassLoader(new FilteredClassLoader("org.springframework.boot.actuate.endpoint.annotation"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(OutboxAdminEndpoint.class);
                });
    }

    @Test
    @DisplayName("有 Micrometer 就注册指标，不需要额外开关")
    void metricsRegisteredWhenMicrometerPresent() {
        runner.run(context -> assertThat(context).hasSingleBean(OutboxMetrics.class));
    }

    @Test
    @DisplayName("没有 Micrometer 时不注册指标，也不影响其它 Bean")
    void metricsSkippedWhenMicrometerMissing() {
        runner.withClassLoader(new FilteredClassLoader("io.micrometer.core.instrument"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(OutboxMetrics.class);
                    assertThat(context).hasSingleBean(OutboxStore.class);
                });
    }
}
