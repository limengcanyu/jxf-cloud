package com.spring.cloud.stock.service.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 库存扣减结果计数：{@code athena.stock.deduct.applied{applied="true|false"}}。
 *
 * <p>200 响应有两种含义：<b>真的扣了</b>（{@code applied=true}）和<b>撞幂等键、库存没动</b>
 * （{@code applied=false}）。只有后者被单独记出来，看板才不会被重复提交的流量糊住。</p>
 *
 * <p>标签值用布尔字面量而不是两个指标名：两条曲线同轴，且与响应体的 {@code applied} 字段同名。</p>
 */
@Component
public class StockDeductAppliedMetrics {

    /**
     * 指标名，Prometheus 里是 {@code athena_stock_deduct_applied_total}。
     */
    public static final String NAME = "athena.stock.deduct.applied";

    /**
     * 真的改动了库存。
     */
    public static final String APPLIED = "true";

    /**
     * 幂等命中：这次之前已经扣过，库存一动不动。
     */
    public static final String SKIPPED = "false";

    private final MeterRegistry registry;

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public StockDeductAppliedMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 记录一次扣减结果，{@code applied} 取 {@link #APPLIED} 或 {@link #SKIPPED}。
     */
    public void record(String applied) {
        counters.computeIfAbsent(applied, key -> Counter.builder(NAME)
                .tag("applied", key)
                .description("库存扣减结果：true 真的扣了，false 幂等命中未改动")
                .register(registry))
                .increment();
    }
}
