package com.spring.cloud.alert.service.release;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 发布记录指标：每个 application 五条 Gauge（冒烟结论、冒烟结束时间、最近一次回滚时间、
 * 最近一次「快速回滚」时间、最近一次「回滚到台账里没发过的版本」时间）。
 * <p>
 * 启动时按 application 回填最近一条（发布与回滚分别回填），进程重启后面板不会突然「没有值」；
 * 回填失败只打 warn——表还没建好时服务照样要能起来，冒烟报告本身仍会落库。
 * <p>
 * 「回滚时间」单独一条而不是复用「冒烟结束时间」：冒烟结论讲的是「这个版本好不好」，
 * 回滚记录讲的是「有人把坏版本撤了」。混用会让回滚把 {@code smoke_ok} 抬回 1，
 * 等于宣称一个没过冒烟的版本没问题。
 * <p>
 * 「快速回滚」是第四条：撤掉的那版活了不到 {@link #FAST_ROLLBACK}。它与「冒烟没过」是两类事——
 * 快速回滚恰恰是冒烟**通过**了的那些，红线该由这条规则来拉。
 * <p>
 * 「回滚到未知版本」是第五条：回滚单里的 {@code rolledBackTo} 在该服务的发布台账里查不到
 * （抄错了版本号，或滚回了一个没走过发布链路的版本）。它和第四条同形——都是时间戳 Gauge、
 * 都只在「发生了」那一刻点亮，一小时后规则自然变假。
 */
@Slf4j
@Component
public class ReleaseReportMetrics {

    private final MeterRegistry registry;

    /** 回填与「快速回滚」判定都要查「回滚单撤的是哪一版」，所以留住它。 */
    private final ReleaseReportRepository repository;

    /** 「发出去没多久就被撤」的判定线；放这里而不是散在服务、规则、面板三处。 */
    static final Duration FAST_ROLLBACK = Duration.ofMinutes(30);

    private final Map<String, Values> values = new ConcurrentHashMap<>();

    public ReleaseReportMetrics(MeterRegistry registry, ReleaseReportRepository repository) {
        this.registry = registry;
        this.repository = repository;
        try {
            repository.findLatestPerApplication(ReleaseRecord.KIND_RELEASE).forEach(this::record);
            for (ReleaseRecord rollback : repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK)) {
                record(rollback);
                // 重启后不补这一条，规则会因为「内存里没值」而失明到下一次回滚
                recordFastRollback(rollback, releasedAt(rollback));
                backfillUnknownRollbackTarget(rollback);
            }
        } catch (RuntimeException e) {
            log.warn("发布记录指标回填失败（表不存在或库不可用），等第一条记录进来再建 series：{}", e.getMessage());
        }
    }

    public void record(ReleaseRecord record) {
        Values refs = values.computeIfAbsent(record.application(), this::register);
        if (Objects.equals(ReleaseRecord.KIND_ROLLBACK, record.kind())) {
            refs.rolledBack().set(record.finishedAt().toEpochMilli() / 1000.0);
            return;
        }
        refs.ok().set(record.ok() ? 1.0 : 0.0);
        refs.finished().set(record.finishedAt().toEpochMilli() / 1000.0);
    }

    /**
     * 记一次「快速回滚」的时间戳。慢回滚不刷新它——这条指标的语义是「最近一次快速回滚」，
     * 被一次正常的回滚刷成新值，就等于每次回滚都报一次警。
     *
     * @param rollback   刚落库（或启动回填时读到）的回滚记录
     * @param releasedAt 它撤掉的那版发布的结束时间；配不上（这版之前没发过东西）时传 {@code null}
     */
    public void recordFastRollback(ReleaseRecord rollback, Instant releasedAt) {
        if (releasedAt == null || rollback.finishedAt() == null) {
            return;
        }
        if (Duration.between(releasedAt, rollback.finishedAt()).compareTo(FAST_ROLLBACK) >= 0) {
            return;
        }
        Values refs = values.computeIfAbsent(rollback.application(), this::register);
        refs.fastRollback().set(rollback.finishedAt().toEpochMilli() / 1000.0);
    }

    /**
     * 回滚单落库后调一次：拿 {@code rolledBackTo} 去发布台账里核对（同服务、{@code kind=release}，
     * {@code revision} 或 {@code image_tag} 精确命中任意一个都算发过）。
     * <p>
     * 查不到才记下这条「滚到了一个台账里没发过的版本」的时间。没给 {@code rolledBackTo}（老调用方、
     * 手工补记录没写版本）就没什么可核对，不查也不报。查库失败只 warn——台账临时查不了，
     * 不能变成「你滚了未知版本」的误报；回滚单本身已落库，不受影响。
     *
     * @param rollback     刚落库（或启动回填时读到）的回滚记录
     * @param rolledBackTo 回滚到的版本（revision 号或镜像 tag），可空
     */
    public void checkRollbackTarget(ReleaseRecord rollback, String rolledBackTo) {
        if (rolledBackTo == null) {
            return;
        }
        try {
            if (!repository.hasReleaseWithVersion(rollback.application(), rolledBackTo)) {
                Values refs = values.computeIfAbsent(rollback.application(), this::register);
                refs.unknownRollback().set(rollback.finishedAt().toEpochMilli() / 1000.0);
            }
        } catch (RuntimeException e) {
            log.warn("核对回滚目标版本失败（application={}、rolledBackTo={}），按无结论处理：{}",
                    rollback.application(), rolledBackTo, e.getMessage());
        }
    }

    /**
     * 启动回填用：最近一张回滚单滚到了台账里没发过的版本时，重启后规则不能失明。
     * {@code rolledBackTo} 只在 {@code report_json} 里、没有独立列，所以要另查一次。
     * 查库失败只 warn（同 {@link #releasedAt(ReleaseRecord)}）。
     */
    private void backfillUnknownRollbackTarget(ReleaseRecord rollback) {
        try {
            repository.findRolledBackTo(rollback.id())
                    .ifPresent(target -> checkRollbackTarget(rollback, target));
        } catch (RuntimeException e) {
            log.warn("回填「回滚到未知版本」时查不到 {} 的 rolledBackTo：{}", rollback.application(), e.getMessage());
        }
    }

    /**
     * 启动回填用：查这条回滚单撤的是哪一版。查库失败按「配不上」处理——服务要能起来，
     * 下一次回滚照样会记。
     */
    private Instant releasedAt(ReleaseRecord rollback) {
        try {
            return repository.findReleaseBefore(rollback.application(), rollback.id())
                    .map(ReleaseRollbackSource::finishedAt)
                    .orElse(null);
        } catch (RuntimeException e) {
            log.warn("回填「快速回滚」时查不到 {} 的前一版：{}", rollback.application(), e.getMessage());
            return null;
        }
    }

    private Values register(String application) {
        AtomicReference<Double> ok = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> finished = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> rolledBack = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> fastRollback = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> unknownRollback = new AtomicReference<>(Double.NaN);
        Gauge.builder("athena.release.smoke.ok", ok, AtomicReference::get)
                .description("最近一次发布冒烟的结论：1 通过 / 0 失败")
                .tags("service", application)
                .strongReference(true)
                .register(registry);
        Gauge.builder("athena.release.finished.timestamp", finished, AtomicReference::get)
                .description("最近一次发布冒烟结束时间（epoch 秒）")
                .tags("service", application)
                .strongReference(true)
                .register(registry);
        Gauge.builder("athena.release.rollback.timestamp", rolledBack, AtomicReference::get)
                .description("最近一次回滚收尾时间（epoch 秒），用来判断「冒烟红了之后有没有人撤」")
                .tags("service", application)
                .strongReference(true)
                .register(registry);
        Gauge.builder("athena.release.rollback.fast.timestamp", fastRollback, AtomicReference::get)
                .description("最近一次「快速回滚」的收尾时间（epoch 秒）：撤掉的那版活了不到 30 分钟")
                .tags("service", application)
                .strongReference(true)
                .register(registry);
        Gauge.builder("athena.release.rollback.unknown.version.timestamp", unknownRollback, AtomicReference::get)
                .description("最近一次「回滚到台账里没发过的版本」的收尾时间（epoch 秒）")
                .tags("service", application)
                .strongReference(true)
                .register(registry);
        return new Values(ok, finished, rolledBack, fastRollback, unknownRollback);
    }

    private record Values(AtomicReference<Double> ok, AtomicReference<Double> finished,
                          AtomicReference<Double> rolledBack, AtomicReference<Double> fastRollback,
                          AtomicReference<Double> unknownRollback) {
    }
}
