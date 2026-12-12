package com.spring.cloud.gateway.support;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 白名单命中计数：{@code athena.gateway.auth.whitelisted{pattern=<配置项>}}。
 *
 * <p>标签值是<b>配置项本身</b>（如 {@code /actuator/**}），不是请求路径：请求路径是无界基数，
 * 每条一个新 series 会打爆 Prometheus；配置项只有几条，series 数量等于名单长度。</p>
 *
 * <p>用途是清理依据：没有任何增量的条目说明是死配置，可以删。名单只会变长——临时放开某条路径后
 * 没人记得撤，而命中白名单意味着不校验 token，这是安全面的事。</p>
 */
@Component
public class AuthWhitelistMetrics {

    /**
     * 指标名，Prometheus 里是 {@code athena_gateway_auth_whitelisted_total}。
     */
    public static final String NAME = "athena.gateway.auth.whitelisted";

    private final MeterRegistry registry;

    /**
     * 按配置项缓存 Counter：Micrometer 注册幂等，缓存只是省掉每次重建 builder 的分配。
     */
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public AuthWhitelistMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 记录一次命中，{@code pattern} 必须是配置里的那一项。
     */
    public void recordWhitelisted(String pattern) {
        counters.computeIfAbsent(pattern, key -> Counter.builder(NAME)
                .tag("pattern", key)
                .description("各条免鉴权配置被命中的次数，用来清理死配置")
                .register(registry))
                .increment();
    }
}
