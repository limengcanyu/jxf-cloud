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
 * 发布记录指标：每个 application 六条 Gauge（冒烟结论、冒烟结束时间、最近一次回滚时间、
 * 最近一次「快速回滚」时间、最近一次「回滚到台账里没发过的版本」时间、
 * 最近一次「一把退回好几个版本」时间）。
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
 * <p>
 * 「回滚跨度」是第六条：这次回滚跳过了 {@link #WIDE_ROLLBACK} 个以上版本。前五条都盯「这一刻坏没坏」，
 * 漏掉的是「连发几版、每版都撑过 30 分钟、之后一把退回」——没撤得快、版本都发过，一条都不会响，
 * 可中间几版的迁移已经落在环境里。同样做成时间戳 Gauge 而不是数值 Gauge：数值是常驻的，
 * 跨度点亮之后只要没人再回滚就一直挂着，告警变成关不掉的噪声。
 */
@Slf4j
@Component
public class ReleaseReportMetrics {

    private final MeterRegistry registry;

    /** 回填与「快速回滚」判定都要查「回滚单撤的是哪一版」，所以留住它。 */
    private final ReleaseReportRepository repository;

    /** 「发出去没多久就被撤」的判定线；放这里而不是散在服务、规则、面板三处。 */
    static final Duration FAST_ROLLBACK = Duration.ofMinutes(30);

    /**
     * 「一次退了好几个版本」的判定线：跨度 2 是连发两版后一把退回，很普通；
     * 3 起才谈得上「一次上了太多」。与 {@link #FAST_ROLLBACK} 一样只在这里定义。
     */
    static final int WIDE_ROLLBACK = 3;

    private final Map<String, Values> values = new ConcurrentHashMap<>();

    public ReleaseReportMetrics(MeterRegistry registry, ReleaseReportRepository repository) {
        this.registry = registry;
        this.repository = repository;
        try {
            repository.findLatestPerApplication(ReleaseRecord.KIND_RELEASE).forEach(this::record);
            for (ReleaseRecord rollback : repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK)) {
                record(rollback);
                // 「撤的是哪一版」「撤回到哪一版」各查一次，三条回滚判定复用，重启后都不会失明
                ReleaseRollbackSource source = releasedFrom(rollback);
                String target = rolledBackTo(rollback);
                recordFastRollback(rollback, source == null ? null : source.finishedAt());
                checkRollbackTarget(rollback, target);
                checkRollbackSpan(rollback, source, target);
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
     * 启动回填用：取这张回滚单的目标版本。{@code rolledBackTo} 只在 {@code report_json} 里、
     * 没有独立列，所以要另查一次。
     * <p>
     * 「回滚到未知版本」与「回滚跨度」两条都要它，所以单独查出来给两边用，而不是各自去查一遍。
     * 查库失败只 warn：重启后不补这两条，等于下一个回滚之前规则失明一会儿，比服务起不来强。
     */
    private String rolledBackTo(ReleaseRecord rollback) {
        try {
            return repository.findRolledBackTo(rollback.id()).orElse(null);
        } catch (RuntimeException e) {
            log.warn("回填时查不到 {} 的 rolledBackTo：{}", rollback.application(), e.getMessage());
            return null;
        }
    }

    /**
     * 启动回填用：查这条回滚单撤的是哪一版。查库失败按「配不上」处理——服务要能起来，
     * 下一次回滚照样会记。
     */
    private ReleaseRollbackSource releasedFrom(ReleaseRecord rollback) {
        try {
            return repository.findReleaseBefore(rollback.application(), rollback.id()).orElse(null);
        } catch (RuntimeException e) {
            log.warn("回填「快速回滚」时查不到 {} 的前一版：{}", rollback.application(), e.getMessage());
            return null;
        }
    }

    /**
     * 回滚单落库后调一次：算这次跳过了几个版本，够宽才记下「一把退回好几个版本」的时间。
     * <p>
     * 位次算法与 {@code GET /release/rollback-targets} 的 {@code maxHops} 是同一套
     * （{@link ReleaseVersionSpans}）——读数和告警必须同一个口径，否则会出现「统计说没跳几版、
     * 告警说跳了三版」。两端任一端认不出（老记录没 {@code revision}/{@code image_tag}、
     * 或压根没有目标版本）就是「算不出」，不点亮：算不出不是 0，更不是「跳了很多版」。
     * <p>
     * 查库失败只 warn，理由同 {@link #checkRollbackTarget(ReleaseRecord, String)}：回滚单已经落库，
     * 指标算不出不能让运维以为回滚失败。
     *
     * @param rollback     刚落库（或启动回填时读到）的回滚记录
     * @param source       它撤掉的那一版（{@code findReleaseBefore} 的结果），可空
     * @param rolledBackTo 回滚到的版本，可空
     */
    public void checkRollbackSpan(ReleaseRecord rollback, ReleaseRollbackSource source, String rolledBackTo) {
        if (source == null || rolledBackTo == null || rollback.finishedAt() == null) {
            return;
        }
        try {
            Map<String, Integer> byApp = ReleaseVersionSpans
                    .positions(repository.findReleaseSequence(rollback.application()))
                    .get(rollback.application());
            Integer hops = ReleaseVersionSpans.hops(byApp, source.revision(), source.imageTag(), rolledBackTo);
            if (hops == null || hops < WIDE_ROLLBACK) {
                return;
            }
            Values refs = values.computeIfAbsent(rollback.application(), this::register);
            refs.wideRollback().set(rollback.finishedAt().toEpochMilli() / 1000.0);
        } catch (RuntimeException e) {
            log.warn("算回滚跨度失败（application={}、rolledBackTo={}），按无结论处理：{}",
                    rollback.application(), rolledBackTo, e.getMessage());
        }
    }

    private Values register(String application) {
        AtomicReference<Double> ok = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> finished = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> rolledBack = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> fastRollback = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> unknownRollback = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> wideRollback = new AtomicReference<>(Double.NaN);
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
        Gauge.builder("athena.release.rollback.wide.timestamp", wideRollback, AtomicReference::get)
                .description("最近一次「一把退回 3 个以上版本」的回滚收尾时间（epoch 秒）")
                .tags("service", application)
                .strongReference(true)
                .register(registry);
        return new Values(ok, finished, rolledBack, fastRollback, unknownRollback, wideRollback);
    }

    private record Values(AtomicReference<Double> ok, AtomicReference<Double> finished,
                          AtomicReference<Double> rolledBack, AtomicReference<Double> fastRollback,
                          AtomicReference<Double> unknownRollback, AtomicReference<Double> wideRollback) {
    }
}
