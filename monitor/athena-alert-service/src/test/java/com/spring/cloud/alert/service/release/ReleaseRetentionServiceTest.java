package com.spring.cloud.alert.service.release;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 留存与清理：只读视图的口径、默认只预演、最新一条不许删、参数下限必须拦得住。
 */
class ReleaseRetentionServiceTest {

    private ReleaseReportRepository repository;

    private ReleaseReportService service;

    @BeforeEach
    void setUp() {
        repository = mock(ReleaseReportRepository.class);
        service = new ReleaseReportService(repository, mock(ReleaseReportMetrics.class));
    }

    @Test
    @DisplayName("容量视图：超期行数与待删行数分开算，每个服务被留住的最新一条标 pinned")
    void summarizesWithPinnedLatestRow() {
        Instant now = Instant.now();
        when(repository.summarize(isNull(), any())).thenReturn(List.of(
                // 只有老数据：最新一条也超期，清理时要留一行，所以待删 = 5 - 1
                new ReleaseRetentionItem("legacy-service", 5, 5, 0,
                        now.minus(Duration.ofDays(300)), now.minus(Duration.ofDays(200)), false),
                // 有老有新：最新一条在窗口内，不钉，待删 = 超期的那 1 行
                new ReleaseRetentionItem("order-service", 3, 1, 0,
                        now.minus(Duration.ofDays(120)), now.minus(Duration.ofHours(2)), false)));

        ReleaseRetentionSummary summary = service.retention(null, null);

        assertEquals(90, summary.olderThanDays());
        assertEquals(8, summary.total());
        assertEquals(6, summary.older());
        assertEquals(5, summary.wouldDelete(), "legacy 4 + order 1；被留住的旧最新一条不算待删");
        assertEquals(1, summary.pinned());
        assertEquals(now.minus(Duration.ofDays(300)).getEpochSecond(), summary.oldestFinishedAt().getEpochSecond());
        assertEquals(now.minus(Duration.ofHours(2)).getEpochSecond(), summary.newestFinishedAt().getEpochSecond());

        ReleaseRetentionItem legacy = summary.applications().get(0);
        assertTrue(legacy.pinned(), "最新一条也超期的服务要标 pinned");
        assertEquals(4, legacy.wouldDelete());
        ReleaseRetentionItem order = summary.applications().get(1);
        assertFalse(order.pinned());
        assertEquals(1, order.wouldDelete());
    }

    @Test
    @DisplayName("按窗口分档：四档分别汇总超期行数，并扣掉各档被钉住的服务")
    void tiersGroupByWindow() {
        Instant now = Instant.now();
        when(repository.summarizeTiers(isNull(), any())).thenReturn(List.of(
                // 只有老数据：最新一条在 200 天前，30/90/180 三档都要留住一行，365 档只算 400 天前那一行
                new ReleaseRetentionTierRow("legacy-service", 5, new int[]{5, 5, 5, 1},
                        now.minus(Duration.ofDays(200))),
                // 有近期数据：最新一条 2 小时前，任何档都不钉它
                new ReleaseRetentionTierRow("order-service", 3, new int[]{0, 0, 0, 0},
                        now.minus(Duration.ofHours(2)))));

        ReleaseRetentionSummary summary = service.retention(null, null);

        List<ReleaseRetentionTier> tiers = summary.tiers();
        assertEquals(4, tiers.size(), "固定四档");
        assertEquals(List.of(30, 90, 180, 365), tiers.stream().map(ReleaseRetentionTier::days).toList());
        assertEquals(List.of(5, 5, 5, 1), tiers.stream().map(ReleaseRetentionTier::older).toList(),
                "四档超期行数分别汇总");
        assertEquals(List.of(1, 1, 1, 0), tiers.stream().map(ReleaseRetentionTier::pinned).toList(),
                "只有 legacy 在 30/90/180 三档被钉住");
        assertEquals(List.of(4, 4, 4, 1), tiers.stream().map(ReleaseRetentionTier::wouldDelete).toList(),
                "被钉住的那一行不算待删");
        for (ReleaseRetentionTier tier : tiers) {
            assertTrue(tier.cutoff().isBefore(now), "每档的 cutoff 都在当前时刻之前");
        }
    }

    @Test
    @DisplayName("按窗口分档：请求里的 olderThanDays 不影响四档，空表时四档全 0")
    void tiersIgnoreRequestWindowAndTolerateEmpty() {
        ReleaseRetentionSummary empty = service.retention(null, 45);

        assertEquals(45, empty.olderThanDays(), "主字段仍按请求的窗口");
        assertEquals(0, empty.total());
        assertEquals(4, empty.tiers().size());
        for (ReleaseRetentionTier tier : empty.tiers()) {
            assertEquals(0, tier.older(), "空表没有超期行");
            assertEquals(0, tier.wouldDelete());
            assertEquals(0, tier.pinned());
            assertNotNull(tier.cutoff(), "空表也要给 cutoff，否则看不出按哪一刻算的");
        }
    }

    @Test
    @DisplayName("按窗口分档：application 过滤要一路透传到仓储")
    void tiersScopedByApplication() {
        service.retention("order-service", null);

        verify(repository).summarizeTiers(eq("order-service"), any());
        verify(repository, never()).summarizeTiers(isNull(), any());
    }

    @Test
    @DisplayName("截止时刻按天数换算：默认 90 天，传 30 天就用 30 天")
    void cutoffFollowsDays() {
        when(repository.summarize(any(), any())).thenReturn(List.of());

        service.retention(null, null);
        Instant defaultCutoff = captureCutoff();
        long defaultDays = Duration.between(defaultCutoff, Instant.now()).toDays();
        assertTrue(defaultDays >= 89 && defaultDays <= 90, "默认应是 90 天，实际 " + defaultDays);

        service.retention("order-service", 30);
        long days = Duration.between(captureCutoff(), Instant.now()).toDays();
        assertTrue(days >= 29 && days <= 30, "传 30 天就该按 30 天算，实际 " + days);
    }

    @Test
    @DisplayName("olderThanDays：不传 90、超上限夹到 3650，小于 30 一律 400")
    void retentionDaysBoundary() {
        assertEquals(90, ReleaseReportService.retentionDays(null));
        assertEquals(30, ReleaseReportService.retentionDays(30));
        assertEquals(3650, ReleaseReportService.retentionDays(99_999));

        assertThrows(ReleaseReportException.class, () -> ReleaseReportService.retentionDays(29));
        assertThrows(ReleaseReportException.class, () -> ReleaseReportService.retentionDays(0));
        assertThrows(ReleaseReportException.class, () -> ReleaseReportService.retentionDays(-1));
    }

    @Test
    @DisplayName("默认只预演：算出该删多少，但一行都不删")
    void cleanupPreviewDoesNotDelete() {
        when(repository.summarize(isNull(), any())).thenReturn(List.of(
                new ReleaseRetentionItem("order-service", 4, 3, 0,
                        Instant.now().minus(Duration.ofDays(200)), Instant.now().minus(Duration.ofDays(150)), false)));

        ReleaseRetentionCleanup cleanup = service.cleanup(null, null, false);

        assertTrue(cleanup.dryRun());
        assertEquals(3, cleanup.wouldDelete());
        assertEquals(0, cleanup.deleted());
        verify(repository, never()).deleteOlderThan(any(), any());
    }

    @Test
    @DisplayName("confirm=true 才真删，deleted 取影响行数而不是预演值")
    void cleanupConfirmedUsesAffectedRows() {
        when(repository.summarize(isNull(), any())).thenReturn(List.of(
                new ReleaseRetentionItem("legacy-service", 5, 5, 0,
                        Instant.now().minus(Duration.ofDays(300)), Instant.now().minus(Duration.ofDays(200)), false)));
        // 预演算出来是 4，但库里其实只删掉 3 行（预演之后又被人删过）：以影响行数为准
        when(repository.deleteOlderThan(isNull(), any())).thenReturn(3);

        ReleaseRetentionCleanup cleanup = service.cleanup(null, null, true);

        assertFalse(cleanup.dryRun());
        assertEquals(4, cleanup.wouldDelete());
        assertEquals(3, cleanup.deleted());
        verify(repository).deleteOlderThan(isNull(), any());
    }

    @Test
    @DisplayName("按服务清理：服务名传给仓储，非法服务名两种接口都 400")
    void cleanupScopedByApplication() {
        when(repository.summarize(eq("order-service"), any())).thenReturn(List.of());
        when(repository.deleteOlderThan(eq("order-service"), any())).thenReturn(0);

        ReleaseRetentionCleanup cleanup = service.cleanup("order-service", 90, true);

        assertEquals(0, cleanup.wouldDelete());
        verify(repository).deleteOlderThan(eq("order-service"), any());

        ReleaseReportException fromSummary = assertThrows(ReleaseReportException.class,
                () -> service.retention("order service", 90));
        assertEquals("400", fromSummary.code());
        assertThrows(ReleaseReportException.class, () -> service.cleanup("order service", 90, false));
    }


    @Test
    @DisplayName("预演也说清「会删掉哪段」：cutoff 只是闸门，被删的行可能都在它之前")
    void cleanupPreviewReportsRange() {
        Instant oldest = Instant.now().minus(Duration.ofDays(200));
        Instant newest = Instant.now().minus(Duration.ofDays(150));
        when(repository.summarize(isNull(), any())).thenReturn(List.of(
                new ReleaseRetentionItem("order-service", 4, 3, 0, oldest,
                        Instant.now().minus(Duration.ofHours(1)), false)));
        when(repository.removedRange(isNull(), any())).thenReturn(new ReleaseRetentionRemoved(oldest, newest));

        ReleaseRetentionCleanup cleanup = service.cleanup(null, null, false);

        assertEquals(oldest, cleanup.removed().oldest(), "预演要给「将会删掉」的那段");
        assertEquals(newest, cleanup.removed().newest());
        verify(repository, never()).deleteOlderThan(any(), any());
    }

    @Test
    @DisplayName("真删的区间在删之前取：删完就查不到了")
    void cleanupConfirmedRangeTakenBeforeDelete() {
        Instant oldest = Instant.now().minus(Duration.ofDays(300));
        Instant newest = Instant.now().minus(Duration.ofDays(120));
        when(repository.summarize(any(), any())).thenReturn(List.of(
                new ReleaseRetentionItem("legacy-service", 5, 5, 0, oldest,
                        Instant.now().minus(Duration.ofDays(200)), false)));
        when(repository.removedRange(any(), any())).thenReturn(new ReleaseRetentionRemoved(oldest, newest));
        when(repository.deleteOlderThan(any(), any())).thenReturn(4);

        ReleaseRetentionCleanup cleanup = service.cleanup(null, null, true);

        assertEquals(4, cleanup.deleted());
        assertEquals(oldest, cleanup.removed().oldest());
        assertEquals(newest, cleanup.removed().newest());
        InOrder order = inOrder(repository);
        order.verify(repository).removedRange(any(), any());
        order.verify(repository).deleteOlderThan(any(), any());
    }

    @Test
    @DisplayName("仓储没给区间也不炸：兜成空区间，两端 null")
    void cleanupToleratesMissingRange() {
        when(repository.summarize(any(), any())).thenReturn(List.of());
        when(repository.removedRange(any(), any())).thenReturn(null);

        ReleaseRetentionCleanup cleanup = service.cleanup(null, null, false);

        assertNotNull(cleanup.removed(), "区间缺失也要给一个空对象，别让调用方吃 NPE");
        assertNull(cleanup.removed().oldest());
        assertNull(cleanup.removed().newest());
    }

    @Test
    @DisplayName("空表：全是 0，最老/最新时间为空，不是 404")
    void emptyTable() {
        when(repository.summarize(any(), any())).thenReturn(List.of());

        ReleaseRetentionSummary summary = service.retention(null, 90);

        assertEquals(0, summary.total());
        assertEquals(0, summary.older());
        assertEquals(0, summary.wouldDelete());
        assertEquals(0, summary.pinned());
        assertNull(summary.oldestFinishedAt());
        assertNull(summary.newestFinishedAt());
        assertTrue(summary.applications().isEmpty());
    }

    private Instant captureCutoff() {
        ArgumentCaptor<Instant> captor = ArgumentCaptor.forClass(Instant.class);
        verify(repository, org.mockito.Mockito.atLeastOnce()).summarize(any(), captor.capture());
        return captor.getValue();
    }
}
