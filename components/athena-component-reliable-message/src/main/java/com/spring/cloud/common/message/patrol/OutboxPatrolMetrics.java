package com.spring.cloud.common.message.patrol;

import com.spring.cloud.common.message.model.OutboxStatus;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 巡检指标：
 * <ul>
 *   <li>{@code athena.outbox.stale{status=pending}} —— 超过 pending-stale 仍在等投递的条数；</li>
 *   <li>{@code athena.outbox.stale{status=sending}} —— 超过 sending-stale 仍被锁住的条数（僵死锁）；</li>
 *   <li>{@code athena.outbox.dead.age} —— 最老死信滞留秒数，没有死信为 0；</li>
 *   <li>{@code athena.outbox.patrol.failures} —— 巡检自己失败的轮数；</li>
 *   <li>{@code athena.outbox.patrol.duration} —— 最近一轮巡检耗时（秒）；</li>
 *   <li>{@code athena.outbox.patrol.runs} —— 累计跑完的轮数（成功失败都算，用于判定「巡检还活着吗」）。</li>
 * </ul>
 *
 * <p>没有可用的 {@link MeterRegistry} 时降级为只写日志：巡检本身仍然跑，只是不出指标。
 *
 * <p>和 {@code athena.outbox.pending} 的区别：那个是「多少条在排队」，这个是「有多少条已经超期」。
 * 量小但全超期，总数指标是绿的，滞留指标才是红的。</p>
 */
public class OutboxPatrolMetrics {

    /**
     * 滞留条数，按状态分。
     */
    public static final String STALE_METRIC = "athena.outbox.stale";

    /**
     * 最老死信滞留秒数。
     */
    public static final String DEAD_AGE_METRIC = "athena.outbox.dead.age";

    /**
     * 巡检失败轮数。
     */
    public static final String FAILURES_METRIC = "athena.outbox.patrol.failures";

    /**
     * 最近一轮巡检耗时，单位秒（Micrometer 的 duration 约定）。
     */
    public static final String DURATION_METRIC = "athena.outbox.patrol.duration";

    /**
     * 累计跑完的轮数：单调递增，唯一用途是回答「巡检还活着吗」。
     *
     * <p>另外几个指标都是「最近一次读数」的 Gauge，巡检停摆时会冻在最后一轮的值上——
     * 恰好那一轮是健康的，看板就一片绿。只有单调计数器能暴露「什么都没发生」。</p>
     */
    public static final String RUNS_METRIC = "athena.outbox.patrol.runs";

    private final AtomicLong stalePending = new AtomicLong();

    private final AtomicLong staleSending = new AtomicLong();

    private final AtomicLong deadAgeSeconds = new AtomicLong();

    private final AtomicLong failures = new AtomicLong();

    /**
     * 累计轮数；成功与失败轮都 +1（失败另有 failures 计数，这里只表达「跑了」）。
     */
    private final AtomicLong runs = new AtomicLong();

    /**
     * 最近一轮巡检耗时（毫秒）；端点直接给毫秒，指标转成秒。
     */
    private final AtomicLong lastRunMillis = new AtomicLong();

    /**
     * 预计下一次巡检的毫秒时间戳，0 表示还没写过（从未启动过定时器）。
     */
    private final AtomicLong nextRunEpochMilli = new AtomicLong();

    public OutboxPatrolMetrics(MeterRegistry registry) {
        if (registry == null) {
            return;
        }
        Gauge.builder(STALE_METRIC, stalePending, AtomicLong::doubleValue)
                .tag("status", "pending")
                .description("超过 pending-stale 仍在等投递的条数")
                .register(registry);
        Gauge.builder(STALE_METRIC, staleSending, AtomicLong::doubleValue)
                .tag("status", "sending")
                .description("超过 sending-stale 仍被锁住的条数")
                .register(registry);
        Gauge.builder(DEAD_AGE_METRIC, deadAgeSeconds, AtomicLong::doubleValue)
                .description("最老死信滞留秒数，没有死信为 0")
                .register(registry);
        FunctionCounter.builder(FAILURES_METRIC, failures, AtomicLong::doubleValue)
                .description("outbox 巡检失败轮数")
                .register(registry);
        Gauge.builder(DURATION_METRIC, lastRunMillis, millis -> millis.get() / 1000.0)
                .description("最近一轮 outbox 巡检耗时（秒）")
                .register(registry);
        FunctionCounter.builder(RUNS_METRIC, runs, AtomicLong::doubleValue)
                .description("outbox 巡检累计轮数，用于停摆检测")
                .register(registry);
    }

    /**
     * 记录一轮滞留读数。
     */
    void record(long pending, long sending) {
        stalePending.set(pending);
        staleSending.set(sending);
    }

    /**
     * 记录最老死信滞留秒数；没有死信传 0。
     */
    void recordDeadAge(double seconds) {
        deadAgeSeconds.set(Math.max(0L, (long) seconds));
    }

    /**
     * 记录本轮巡检耗时（毫秒），成功与失败轮都要记。
     */
    void recordRunMillis(long millis) {
        lastRunMillis.set(Math.max(0L, millis));
    }

    /**
     * 记录预计下一次执行时间，由调度器在本轮结束后（或启动时）写入。
     */
    void recordNextRunAt(Instant nextRunAt) {
        nextRunEpochMilli.set(nextRunAt == null ? 0L : nextRunAt.toEpochMilli());
    }

    /**
     * 记录「跑完了一轮」。成功与失败都要记：失败轮同样证明调度器还活着，
     * 那类问题由 {@code failures} 单独表达。
     */
    void recordRun() {
        runs.incrementAndGet();
    }

    /**
     * 记录一轮失败。
     */
    void recordFailure() {
        failures.incrementAndGet();
    }

    /**
     * 上一轮巡检的读数快照，给管理端点用；不暴露内部字段。
     */
    public Snapshot snapshot() {
        long nextRun = nextRunEpochMilli.get();
        return new Snapshot(stalePending.get(), staleSending.get(), deadAgeSeconds.get(), failures.get(),
                lastRunMillis.get(), nextRun == 0L ? null : Instant.ofEpochMilli(nextRun));
    }

    long stale(OutboxStatus status) {
        return status == OutboxStatus.SENDING ? staleSending.get() : stalePending.get();
    }

    long deadAgeSeconds() {
        return deadAgeSeconds.get();
    }

    double failures() {
        return failures.get();
    }

    long runs() {
        return runs.get();
    }

    /**
     * 读数快照。{@code deadAgeSeconds} 没有死信时为 0；{@code failures} 是累计值；
     * {@code lastRunMillis} 是最近一轮耗时（从未跑过为 0）；
     * {@code nextRunAt} 是预计下一轮时间，从未跑过为 {@code null}。
     */
    public record Snapshot(long stalePending, long staleSending, long deadAgeSeconds, long failures,
                           long lastRunMillis, Instant nextRunAt) {
    }
}
