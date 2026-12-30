package com.spring.cloud.common.monitoring.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * application 标签的装配测试。分两层：
 * <ul>
 *   <li>名字换算：前缀去掉、空名兜底，纯字符串逻辑；</li>
 *   <li>标签真的挂到指标上：走 {@link io.micrometer.core.instrument.MeterRegistry#config()} 的 commonTags，
 *       最后用 Prometheus 的文本输出断言——那是 /actuator/prometheus 交给 Prometheus 的同一份文本。</li>
 * </ul>
 */
class AthenaMetricsAutoConfigurationTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(AthenaMetricsAutoConfiguration.class));

    @Test
    @DisplayName("spring-cloud-order-service 换算成 order-service，与 prometheus job 名同词")
    void stripsServiceNamePrefix() {
        MockEnvironment environment = new MockEnvironment().withProperty("spring.application.name", "spring-cloud-order-service");
        assertThat(AthenaMetricsAutoConfiguration.applicationName(environment)).isEqualTo("order-service");
    }

    @Test
    @DisplayName("不带前缀的名字原样保留")
    void keepsNameWithoutPrefix() {
        MockEnvironment environment = new MockEnvironment().withProperty("spring.application.name", "athena-api-docs");
        assertThat(AthenaMetricsAutoConfiguration.applicationName(environment)).isEqualTo("athena-api-docs");
    }

    @Test
    @DisplayName("没配 spring.application.name 时给一个显眼的兜底值，不要静默变成空标签")
    void fallsBackWhenNameMissing() {
        assertThat(AthenaMetricsAutoConfiguration.applicationName(new MockEnvironment()))
                .isEqualTo(AthenaMetricsAutoConfiguration.UNKNOWN_APPLICATION);
    }

    @Test
    @DisplayName("引入即装配：上下文里有那个 customizer")
    void registersCustomizer() {
        runner.withPropertyValues("spring.application.name=spring-cloud-order-service")
                .run(context -> assertThat(context).hasBean("athenaApplicationTagCustomizer"));
    }

    @Test
    @DisplayName("imports 文件里登记了本类——服务引入这个组件就会自动生效，不用各自写 @Import")
    void registeredInAutoConfigurationImports() throws Exception {
        String resource = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
        try (var in = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("imports 资源存在").isNotNull();
            assertThat(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .contains(AthenaMetricsAutoConfiguration.class.getName());
        }
    }

    @Test
    @DisplayName("commonTags 之后，指标上带 application 标签")
    void tagAppliedToMeters() {
        MeterRegistry registry = new SimpleMeterRegistry();
        customizer("spring-cloud-stock-service").customize(registry);

        registry.counter("athena_test_counter").increment();

        assertThat(registry.get("athena_test_counter").counter().getId().getTag("application"))
                .isEqualTo("stock-service");
    }

    @Test
    @DisplayName("Prometheus 文本输出里出现 application=\"point-service\"——这就是 /actuator/prometheus 交出去的内容")
    void appearsInPrometheusScrapeText() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        customizer("spring-cloud-point-service").customize(registry);

        registry.counter("athena_test_counter").increment();

        assertThat(registry.scrape())
                .contains("athena_test_counter_total{application=\"point-service\"}");
    }

    private org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer<MeterRegistry> customizer(
            String applicationName) {
        MockEnvironment environment = new MockEnvironment().withProperty("spring.application.name", applicationName);
        return new AthenaMetricsAutoConfiguration().athenaApplicationTagCustomizer(environment);
    }
}
