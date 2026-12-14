package com.spring.cloud.alert.service.release;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 发布记录指标：每个 application 三条 Gauge（冒烟结论、冒烟结束时间、最近一次回滚时间）。
 * <p>
 * 启动时按 application 回填最近一条（发布与回滚分别回填），进程重启后面板不会突然「没有值」；
 * 回填失败只打 warn——表还没建好时服务照样要能起来，冒烟报告本身仍会落库。
 * <p>
 * 「回滚时间」单独一条而不是复用「冒烟结束时间」：冒烟结论讲的是「这个版本好不好」，
 * 回滚记录讲的是「有人把坏版本撤了」。混用会让回滚把 {@code smoke_ok} 抬回 1，
 * 等于宣称一个没过冒烟的版本没问题。
 */
@Slf4j
@Component
public class ReleaseReportMetrics {

    private final MeterRegistry registry;

    private final Map<String, Values> values = new ConcurrentHashMap<>();

    public ReleaseReportMetrics(MeterRegistry registry, ReleaseReportRepository repository) {
        this.registry = registry;
        try {
            repository.findLatestPerApplication(ReleaseRecord.KIND_RELEASE).forEach(this::record);
            repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK).forEach(this::record);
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

    private Values register(String application) {
        AtomicReference<Double> ok = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> finished = new AtomicReference<>(Double.NaN);
        AtomicReference<Double> rolledBack = new AtomicReference<>(Double.NaN);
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
        return new Values(ok, finished, rolledBack);
    }

    private record Values(AtomicReference<Double> ok, AtomicReference<Double> finished,
                          AtomicReference<Double> rolledBack) {
    }
}
