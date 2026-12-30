package com.spring.cloud.common.monitoring.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * 给所有指标挂一个 {@code application} 标签，值取 {@code spring.application.name} 去掉 {@code spring-cloud-} 前缀。
 * <p>
 * 为什么非要有这个标签：告警规则按它分组（{@code sum by (application)}）、Alertmanager 按它分组与抑制
 * （{@code group_by: [alertname, application]}、{@code inhibit_rules.equal: [application]}）、
 * 通知模板按它渲染「服务：…」。这三处都写死了这个名字，可 Micrometer 的 {@code http_server_requests_*}
 * 只带 {@code method/uri/status/outcome}，没有任何地方注册过 {@code application}——
 * 于是分组退化成按 alertname、抑制退化成「全机器算同一个服务」、通知里永远显示不出是哪个服务。
 * <p>
 * 值为什么去前缀：本仓 9 个服务的 {@code spring.application.name} 都是
 * {@code spring-cloud-<服务名>}，而 {@code deploy/monitoring/prometheus/prometheus.yml} 的
 * {@code job_name} 与规则里 6 处 {@code job="order-service"} 这种过滤用的都是不含前缀的名字。
 * 标签值跟 job 对齐，值班看到的「服务」和看板里的 job 才是同一个词。
 */
@AutoConfiguration
@ConditionalOnClass({MeterRegistry.class, MeterRegistryCustomizer.class})
public class AthenaMetricsAutoConfiguration {

    /** 服务名统一前缀：去掉它才与 prometheus job 名、规则里的 job 过滤值一致。 */
    static final String SERVICE_NAME_PREFIX = "spring-cloud-";

    /** 拿不到 spring.application.name 时的兜底值：宁可显示一个明显的假名字，也不要静默变成空串。 */
    static final String UNKNOWN_APPLICATION = "athena-unknown";

    @Bean
    @ConditionalOnMissingBean(name = "athenaApplicationTagCustomizer")
    public MeterRegistryCustomizer<MeterRegistry> athenaApplicationTagCustomizer(Environment environment) {
        String application = applicationName(environment);
        return registry -> registry.config().commonTags("application", application);
    }

    /**
     * {@code spring.application.name} → 指标标签值。抽成静态方法是为了能单独测这两个分支，
     * 不必为了断言一个字符串去起一个 Spring 上下文。
     */
    static String applicationName(Environment environment) {
        String name = environment.getProperty("spring.application.name", "").trim();
        if (name.isEmpty()) {
            return UNKNOWN_APPLICATION;
        }
        return name.startsWith(SERVICE_NAME_PREFIX) ? name.substring(SERVICE_NAME_PREFIX.length()) : name;
    }
}
