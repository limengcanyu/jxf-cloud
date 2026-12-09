package com.spring.cloud.common.config;

import com.spring.cloud.common.advice.ResponseControllerAdvice;
import com.spring.cloud.common.filter.SecurityFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class AthenaCommonAutoConfigurationTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AthenaCommonAutoConfiguration.class));

    @Test
    @DisplayName("Servlet 应用自动装配安全过滤器与统一异常处理")
    void registersServletComponents() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(SecurityFilter.class);
            assertThat(context).hasSingleBean(ResponseControllerAdvice.class);
        });
    }
}
