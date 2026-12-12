package com.spring.cloud.gateway.support;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 下游失败指标：{@code athena.gateway.downstream.failure{type=unavailable|timeout, route=<路由 id>}}。
 *
 * <p>带 {@code route} 标签是因为按路由设了不同超时（见 docs/design/gateway-route-timeout.md）：
 * 「哪条路由在超时」需要一眼看出来，而不是去日志里翻。路由 id 是有限集合（当前 4 个），
 * 多几个 series 的成本可以忽略——早先「不带 route 标签」的理由在只有全局超时时才成立。</p>
 *
 * <p>路由还没匹配上就失败时记 {@code route=unknown}：这类条目通常意味着 discovery/配置问题，
 * 而不是下游慢，必须能和具体路由分开看。</p>
 */
@Component
public class DownstreamFailureMetrics {

    /**
     * 指标名，Prometheus 里是 {@code athena_gateway_downstream_failure_total}。
     */
    public static final String NAME = "athena.gateway.downstream.failure";

    /**
     * 拿不到路由时的兜底标签值。
     */
    static final String UNKNOWN_ROUTE = "unknown";

    private final MeterRegistry registry;

    /**
     * 按 {@code type|route} 缓存 Counter：Micrometer 注册本身幂等，但每次重建 builder 是白白的分配。
     */
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public DownstreamFailureMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 连接被拒、域名解析失败、503、502 都算「没连上」。
     */
    public void recordUnavailable(String route) {
        counter("unavailable", route).increment();
    }

    /**
     * 等不到响应。
     */
    public void recordTimeout(String route) {
        counter("timeout", route).increment();
    }

    private Counter counter(String type, String route) {
        String tag = route == null || route.isBlank() ? UNKNOWN_ROUTE : route;
        return counters.computeIfAbsent(type + '|' + tag, key -> Counter.builder(NAME)
                .tag("type", type)
                .tag("route", tag)
                .description("按路由统计的下游不可用/超时次数")
                .register(registry));
    }
}
