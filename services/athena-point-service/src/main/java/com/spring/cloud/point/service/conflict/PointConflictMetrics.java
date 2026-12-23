package com.spring.cloud.point.service.conflict;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 冲突明细的写入侧指标：
 * <ul>
 *   <li>{@code athena.point.conflict{kind=deduct|adjust|credit}} —— 成功写入的明细条数，等于冲突发生次数；</li>
 *   <li>{@code athena.point.conflict.failed} —— 明细写入失败次数（表缺失、库不可用）。</li>
 * </ul>
 *
 * <p>为什么不加 {@code biz_key} 标签：幂等键的基数等于业务笔数，加到标签上会炸出高基数；
 * 要按钥匙查，走 {@code GET /point/idempotency-conflict?bizKey=}。</p>
 *
 * <p>为什么不复用 {@code athena.point.deduct❴result=reused❵}：那三个答的是「某条业务路径的结果分布」，
 * 这个答的是「冲突事件总量」，混在一起两边都别扭。</p>
 */
@Component
public class PointConflictMetrics {

    private final MeterRegistry registry;

    /**
     * 按 {@code kind} 缓存 Counter：Micrometer 自己也会按 id 去重，但每次拼 id 仍有开销，
     * 冲突是低频事件，这里缓存只是让热路径干净一点。
     */
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    private final Counter failed;

    public PointConflictMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.failed = Counter.builder("athena.point.conflict.failed")
                .description("冲突明细写入失败次数")
                .register(registry);
    }

    /**
     * 记一条成功写入的明细。指标标签用小写，与表里大写的 {@code kind} 互不改写。
     */
    void recorded(String kind) {
        counters.computeIfAbsent(kind, key -> Counter.builder("athena.point.conflict")
                .tag("kind", key.toLowerCase())
                .description("幂等键冲突明细写入条数")
                .register(registry)).increment();
    }

    /**
     * 记一次写入失败：明细丢了，证据本身不可靠，必须在监控上看得到。
     */
    void failed() {
        failed.increment();
    }

    /**
     * 某个 {@code kind} 的成功写入条数，测试与端点用。
     */
    double recordedCount(String kind) {
        Counter counter = counters.get(kind);
        return counter == null ? 0.0 : counter.count();
    }

    /**
     * 写入失败次数。
     */
    double failedCount() {
        return failed.count();
    }
}
