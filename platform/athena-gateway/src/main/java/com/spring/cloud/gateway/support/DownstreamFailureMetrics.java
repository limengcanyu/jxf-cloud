package com.spring.cloud.gateway.support;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * 下游失败指标：{@code athena.gateway.downstream.failure{type=unavailable|timeout}}。
 *
 * <p>不带 route 标签：路由 id 来自配置，改动频繁，做成标签会在 Prometheus 里留下一堆历史
 * series；定位具体下游看网关 WARN 日志里的 path。</p>
 */
@Component
public class DownstreamFailureMetrics {

    private final Counter unavailable;

    private final Counter timeout;

    public DownstreamFailureMetrics(MeterRegistry registry) {
        this.unavailable = Counter.builder("athena.gateway.downstream.failure")
                .tag("type", "unavailable")
                .description("网关连不上下游/找不到实例的次数")
                .register(registry);
        this.timeout = Counter.builder("athena.gateway.downstream.failure")
                .tag("type", "timeout")
                .description("网关等待下游响应的超时次数")
                .register(registry);
    }

    /**
     * 连接被拒、域名解析失败、503、502 都算「没连上」。
     */
    public void recordUnavailable() {
        unavailable.increment();
    }

    /**
     * 等不到响应。
     */
    public void recordTimeout() {
        timeout.increment();
    }

    Counter unavailableCounter() {
        return unavailable;
    }

    Counter timeoutCounter() {
        return timeout;
    }
}
