package com.spring.cloud.point.service.expiry;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 过期任务的运行指标，只回答「任务还活着吗、跑一轮多久」：
 * <ul>
 *   <li>{@code athena.point.expire.runs} —— 累计跑完的轮数（成功失败都算）；</li>
 *   <li>{@code athena.point.expire.duration} —— 最近一轮耗时（秒）；</li>
 *   <li>{@code athena.point.expire.round.failures} —— 整轮失败的次数（数据库不可用、表未建）。</li>
 * </ul>
 *
 * <p>为什么需要 {@code runs}：{@code expired}/{@code duration} 都是「最近一次读数」，任务停了会冻在
 * 最后一轮的值上——恰好那一轮没有到期批次、耗时也正常，看板一片绿。只有单调计数器能暴露
 * 「什么都没发生」。业务侧的失败（余额不足等）由 {@link PointExpirer#FAILED_METRIC} 单独计，
 * 这里只记「这一轮整个抛异常了」。
 *
 * <p>没有可用的 {@link MeterRegistry} 时降级为不记录：任务照跑，只是不出指标。
 */
public class PointExpireMetrics {

    /**
     * 累计轮数：单调递增，用来判断任务是否还在跑。
     */
    public static final String RUNS_METRIC = "athena.point.expire.runs";

    /**
     * 最近一轮耗时，单位秒。
     */
    public static final String DURATION_METRIC = "athena.point.expire.duration";

    /**
     * 整轮失败的次数。
     */
    public static final String FAILURES_METRIC = "athena.point.expire.round.failures";

    private final Counter runs;

    private final Counter failures;

    private final AtomicLong lastRunMillis = new AtomicLong();

    public PointExpireMetrics(MeterRegistry registry) {
        if (registry == null) {
            this.runs = null;
            this.failures = null;
            return;
        }
        this.runs = Counter.builder(RUNS_METRIC)
                .description("积分过期任务累计跑完的轮数（成功失败都算）")
                .register(registry);
        this.failures = Counter.builder(FAILURES_METRIC)
                .description("积分过期任务整轮失败的次数")
                .register(registry);
        Gauge.builder(DURATION_METRIC, lastRunMillis, AtomicLong::doubleValue)
                .baseUnit("seconds")
                .description("积分过期任务最近一轮耗时")
                .register(registry);
    }

    /**
     * 记一轮：成功与否都算跑过，顺带刷新耗时。
     *
     * @param elapsedMillis 本轮墙钟耗时（毫秒）
     */
    public void recordRun(long elapsedMillis) {
        lastRunMillis.set(Math.max(elapsedMillis, 0L));
        if (runs != null) {
            runs.increment();
        }
    }

    /**
     * 记一次整轮失败（异常从 {@link PointExpirer#expireOnce()} 抛出）。
     */
    public void recordFailure() {
        if (failures != null) {
            failures.increment();
        }
    }

    /**
     * 最近一轮耗时（毫秒）；一次都没跑过时为 0。
     */
    public long lastRunMillis() {
        return lastRunMillis.get();
    }

    /**
     * 累计跑完的轮数，管理端点用；没有注册表时为 0。
     */
    public long runs() {
        return runs == null ? 0 : (long) runs.count();
    }

    /**
     * 整轮失败的次数，管理端点用；没有注册表时为 0。
     */
    public long failures() {
        return failures == null ? 0 : (long) failures.count();
    }
}
