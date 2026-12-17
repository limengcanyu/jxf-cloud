package com.spring.cloud.alert.service.release;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「快速回滚」那条 Gauge：什么时候该有值、什么时候该一直空着。
 */
class ReleaseReportMetricsTest {

    private SimpleMeterRegistry registry;

    private ReleaseReportRepository repository;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        repository = mock(ReleaseReportRepository.class);
        when(repository.findLatestPerApplication(any())).thenReturn(List.of());
    }

    @Test
    @DisplayName("发出去十分钟就被撤：记下回滚时间，值就是那次回滚的 epoch 秒")
    void marksFastRollback() {
        new ReleaseReportMetrics(registry, repository).recordFastRollback(
                rollback(7L, Instant.parse("2026-12-14T10:10:00Z")),
                Instant.parse("2026-12-14T10:00:00Z"));

        double value = registry.get("athena.release.rollback.fast.timestamp")
                .tag("service", "order-service").gauge().value();
        assertEquals(Instant.parse("2026-12-14T10:10:00Z").getEpochSecond(), value, 0.001);
    }

    @Test
    @DisplayName("活够了才撤、或根本无法判断活了多久：都不该刷新这条指标")
    void skipsSlowOrUnknownRollback() {
        ReleaseReportMetrics metrics = new ReleaseReportMetrics(registry, repository);

        metrics.recordFastRollback(rollback(7L, Instant.parse("2026-12-14T12:00:00Z")),
                Instant.parse("2026-12-14T10:00:00Z"));
        metrics.recordFastRollback(rollback(7L, Instant.parse("2026-12-14T12:00:00Z")), null);

        assertNull(registry.find("athena.release.rollback.fast.timestamp")
                        .tag("service", "order-service").gauge(),
                "慢回滚与配不上前一版的都不算，连 series 都不建——让每次正常回滚都报警是更糟的结果");
    }

    @Test
    @DisplayName("启动回填：最近一条回滚也是快速回滚的话，重启后规则不能失明")
    void backfillsOnStartup() {
        when(repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK))
                .thenReturn(List.of(rollback(9L, Instant.parse("2026-12-14T10:10:00Z"))));
        when(repository.findReleaseBefore("order-service", 9L)).thenReturn(Optional.of(
                new ReleaseRollbackSource(8L, "registry/athena/order:1.4.0", "43",
                        Instant.parse("2026-12-14T10:00:00Z"))));

        new ReleaseReportMetrics(registry, repository);

        assertEquals(Instant.parse("2026-12-14T10:10:00Z").getEpochSecond(),
                registry.get("athena.release.rollback.fast.timestamp").tag("service", "order-service")
                        .gauge().value(), 0.001);
    }

    @Test
    @DisplayName("回填时查前一版失败：只影响这一条，服务照样起得来")
    void backfillSurvivesQueryFailure() {
        when(repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK))
                .thenReturn(List.of(rollback(9L, Instant.parse("2026-12-14T10:10:00Z"))));
        when(repository.findReleaseBefore(anyString(), anyLong())).thenThrow(new IllegalStateException("表还没建好"));

        new ReleaseReportMetrics(registry, repository);

        assertTrue(Double.isNaN(registry.get("athena.release.rollback.fast.timestamp")
                .tag("service", "order-service").gauge().value()));
    }

    @Test
    @DisplayName("回填整体失败（表不存在）：不打指标也不报错，第一条记录进来再建 series")
    void backfillFailureIsOnlyWarn() {
        when(repository.findLatestPerApplication(any())).thenThrow(new IllegalStateException("表不存在"));

        new ReleaseReportMetrics(registry, repository);

        assertEquals(0, registry.getMeters().size(), "什么都没有建，但不该抛出去");
        verify(repository, never()).findReleaseBefore(anyString(), anyLong());
    }

    private static ReleaseRecord rollback(long id, Instant finishedAt) {
        return new ReleaseRecord(id, "order-service", ReleaseRecord.KIND_ROLLBACK, null, finishedAt, true,
                null, null, 0, 0, null, null, null, null, finishedAt);
    }
}
