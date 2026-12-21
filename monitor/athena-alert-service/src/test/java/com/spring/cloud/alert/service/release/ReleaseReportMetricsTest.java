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
import static org.mockito.Mockito.times;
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

    @Test
    @DisplayName("回滚目标是台账里没发过的版本：记下这次回滚时间，值就是回滚收尾的 epoch 秒")
    void marksUnknownRollbackTarget() {
        when(repository.hasReleaseWithVersion("order-service", "41")).thenReturn(false);

        new ReleaseReportMetrics(registry, repository).checkRollbackTarget(
                rollback(7L, Instant.parse("2026-12-14T10:10:00Z")), "41");

        double value = registry.get("athena.release.rollback.unknown.version.timestamp")
                .tag("service", "order-service").gauge().value();
        assertEquals(Instant.parse("2026-12-14T10:10:00Z").getEpochSecond(), value, 0.001);
    }

    @Test
    @DisplayName("回滚目标在台账里查得到、或根本没给 rolledBackTo：都不亮灯，也不建这条 series")
    void skipsKnownOrAbsentRollbackTarget() {
        ReleaseReportMetrics metrics = new ReleaseReportMetrics(registry, repository);
        when(repository.hasReleaseWithVersion("order-service", "41")).thenReturn(true);

        metrics.checkRollbackTarget(rollback(7L, Instant.parse("2026-12-14T10:10:00Z")), "41");
        metrics.checkRollbackTarget(rollback(7L, Instant.parse("2026-12-14T10:10:00Z")), null);

        assertNull(registry.find("athena.release.rollback.unknown.version.timestamp")
                        .tag("service", "order-service").gauge(),
                "发过的版本或没给版本都不该报警：查得着就安静，没给就无从核对");
        verify(repository, times(1)).hasReleaseWithVersion("order-service", "41");
    }

    @Test
    @DisplayName("核对台账时查库失败：只 warn、不点亮（台账临时查不了不是「滚了未知版本」）")
    void checkRollbackTargetSurvivesQueryFailure() {
        when(repository.hasReleaseWithVersion(anyString(), anyString())).thenThrow(new IllegalStateException("库挂了"));

        new ReleaseReportMetrics(registry, repository).checkRollbackTarget(
                rollback(7L, Instant.parse("2026-12-14T10:10:00Z")), "41");

        assertNull(registry.find("athena.release.rollback.unknown.version.timestamp")
                .tag("service", "order-service").gauge());
    }

    @Test
    @DisplayName("启动回填：最近一张回滚单滚到了未知版本，重启后规则不能失明")
    void backfillsUnknownRollbackTargetOnStartup() {
        when(repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK))
                .thenReturn(List.of(rollback(9L, Instant.parse("2026-12-14T10:10:00Z"))));
        when(repository.findRolledBackTo(9L)).thenReturn(Optional.of("41"));
        when(repository.hasReleaseWithVersion("order-service", "41")).thenReturn(false);

        new ReleaseReportMetrics(registry, repository);

        assertEquals(Instant.parse("2026-12-14T10:10:00Z").getEpochSecond(),
                registry.get("athena.release.rollback.unknown.version.timestamp").tag("service", "order-service")
                        .gauge().value(), 0.001);
    }

    @Test
    @DisplayName("启动回填：回滚目标在台账里查得到就安静；查 rolledBackTo 本身失败也只 warn、不打指标")
    void backfillKnownOrBrokenRollbackTargetIsQuiet() {
        when(repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK))
                .thenReturn(List.of(rollback(9L, Instant.parse("2026-12-14T10:10:00Z"))));
        when(repository.findRolledBackTo(9L)).thenReturn(Optional.of("41"));
        when(repository.hasReleaseWithVersion("order-service", "41")).thenReturn(true);

        new ReleaseReportMetrics(registry, repository);

        assertTrue(Double.isNaN(registry.get("athena.release.rollback.unknown.version.timestamp")
                .tag("service", "order-service").gauge().value()));

        SimpleMeterRegistry brokenRegistry = new SimpleMeterRegistry();
        when(repository.findRolledBackTo(9L)).thenThrow(new IllegalStateException("表还没建好"));
        new ReleaseReportMetrics(brokenRegistry, repository);
        assertTrue(Double.isNaN(brokenRegistry.get("athena.release.rollback.unknown.version.timestamp")
                .tag("service", "order-service").gauge().value()), "查不到 rolledBackTo 就不该亮灯");
    }

    @Test
    @DisplayName("一把退回三个版本：记下这次回滚时间，值就是回滚收尾的 epoch 秒")
    void marksWideRollback() {
        when(repository.findReleaseSequence("order-service"))
                .thenReturn(List.of(entry("61"), entry("62"), entry("63"), entry("64")));

        new ReleaseReportMetrics(registry, repository).checkRollbackSpan(
                rollback(7L, Instant.parse("2026-12-20T10:10:00Z")),
                new ReleaseRollbackSource(6L, "registry/athena/order:1.4.0", "64",
                        Instant.parse("2026-12-20T10:00:00Z")),
                "61");

        assertEquals(Instant.parse("2026-12-20T10:10:00Z").getEpochSecond(),
                registry.get("athena.release.rollback.wide.timestamp").tag("service", "order-service")
                        .gauge().value(), 0.001);
    }

    @Test
    @DisplayName("只退两版、或目标版本压根认不出：都不该亮灯，也不建这条 series")
    void skipsNarrowOrUnknownRollback() {
        when(repository.findReleaseSequence("order-service"))
                .thenReturn(List.of(entry("61"), entry("62"), entry("63"), entry("64")));
        ReleaseReportMetrics metrics = new ReleaseReportMetrics(registry, repository);

        metrics.checkRollbackSpan(rollback(7L, Instant.parse("2026-12-20T10:10:00Z")),
                new ReleaseRollbackSource(6L, "registry/athena/order:1.4.0", "64",
                        Instant.parse("2026-12-20T10:00:00Z")), "62");
        metrics.checkRollbackSpan(rollback(7L, Instant.parse("2026-12-20T10:10:00Z")),
                new ReleaseRollbackSource(6L, "registry/athena/order:1.4.0", "64",
                        Instant.parse("2026-12-20T10:00:00Z")), "99");

        assertNull(registry.find("athena.release.rollback.wide.timestamp")
                        .tag("service", "order-service").gauge(),
                "跨度 2 是连发两版的普通操作；认不出的版本是「算不出」，不是「跳了很多版」");
    }

    @Test
    @DisplayName("没给被撤那版、或没给目标版本：不查序列、不亮灯")
    void skipsWideRollbackWithoutBothEnds() {
        ReleaseReportMetrics metrics = new ReleaseReportMetrics(registry, repository);
        ReleaseRecord rollback = rollback(7L, Instant.parse("2026-12-20T10:10:00Z"));
        ReleaseRollbackSource source = new ReleaseRollbackSource(6L, "registry/athena/order:1.4.0", "64",
                Instant.parse("2026-12-20T10:00:00Z"));

        metrics.checkRollbackSpan(rollback, source, null);
        metrics.checkRollbackSpan(rollback, null, "61");

        assertNull(registry.find("athena.release.rollback.wide.timestamp")
                .tag("service", "order-service").gauge());
        verify(repository, never()).findReleaseSequence(anyString());
    }

    @Test
    @DisplayName("查序列失败：只 warn、不点亮（算不出不是「你跳了三个版本」）")
    void checkRollbackSpanSurvivesQueryFailure() {
        when(repository.findReleaseSequence(anyString())).thenThrow(new IllegalStateException("库挂了"));

        new ReleaseReportMetrics(registry, repository).checkRollbackSpan(
                rollback(7L, Instant.parse("2026-12-20T10:10:00Z")),
                new ReleaseRollbackSource(6L, "registry/athena/order:1.4.0", "64",
                        Instant.parse("2026-12-20T10:00:00Z")), "61");

        assertNull(registry.find("athena.release.rollback.wide.timestamp")
                .tag("service", "order-service").gauge());
    }

    @Test
    @DisplayName("启动回填：最近一张回滚单就是一把退回好几个版本，重启后规则不能失明")
    void backfillsWideRollbackOnStartup() {
        when(repository.findLatestPerApplication(ReleaseRecord.KIND_ROLLBACK))
                .thenReturn(List.of(rollback(9L, Instant.parse("2026-12-20T10:10:00Z"))));
        when(repository.findReleaseBefore("order-service", 9L)).thenReturn(Optional.of(
                new ReleaseRollbackSource(8L, "registry/athena/order:1.4.0", "64",
                        Instant.parse("2026-12-20T10:00:00Z"))));
        when(repository.findRolledBackTo(9L)).thenReturn(Optional.of("61"));
        when(repository.hasReleaseWithVersion("order-service", "61")).thenReturn(true);
        when(repository.findReleaseSequence("order-service"))
                .thenReturn(List.of(entry("61"), entry("62"), entry("63"), entry("64")));

        new ReleaseReportMetrics(registry, repository);

        assertEquals(Instant.parse("2026-12-20T10:10:00Z").getEpochSecond(),
                registry.get("athena.release.rollback.wide.timestamp").tag("service", "order-service")
                        .gauge().value(), 0.001);
    }

    private static ReleaseVersionEntry entry(String revision) {
        return new ReleaseVersionEntry("order-service", revision, "registry/athena/order:" + revision);
    }

    private static ReleaseRecord rollback(long id, Instant finishedAt) {
        return new ReleaseRecord(id, "order-service", ReleaseRecord.KIND_ROLLBACK, null, finishedAt, true,
                null, null, 0, 0, null, null, null, null, null, null, finishedAt);
    }
}
