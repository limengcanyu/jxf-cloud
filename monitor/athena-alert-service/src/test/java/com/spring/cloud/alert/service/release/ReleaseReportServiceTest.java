package com.spring.cloud.alert.service.release;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 报告校验：六类拒绝原因必须在落库之前拦下，脏数据不许进 release_record。
 */
class ReleaseReportServiceTest {

    private ReleaseReportRepository repository;

    private ReleaseReportMetrics metrics;

    private ReleaseReportService service;

    @BeforeEach
    void setUp() {
        repository = mock(ReleaseReportRepository.class);
        metrics = mock(ReleaseReportMetrics.class);
        service = new ReleaseReportService(repository, metrics);
    }

    @Test
    @DisplayName("合法报告：落库字段完整，指标同步，返回记录")
    void recordsValidReport() {
        ReleaseRecord record = service.record("order-service", null, report(true, 11, 0, "1001"));

        assertEquals("order-service", record.application());
        assertTrue(record.ok());
        assertEquals(11, record.passed());
        assertEquals(0, record.failed());
        assertEquals("1001", record.orderId());
        assertEquals("smoke-1", record.requestNo());
        assertEquals(Instant.parse("2026-12-13T12:00:00Z"), record.finishedAt());

        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository).insert(captor.capture());
        assertTrue(captor.getValue().reportJson().contains("\"ok\":true"), "报告原文要整份留下");
        verify(metrics).record(record);
    }

    @Test
    @DisplayName("缺 application / 含非法字符：400，不落库")
    void rejectsBadApplication() {
        assertCode("400", () -> service.record(null, null, report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("  ", null, report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order service", null, report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("a".repeat(129), null, report(true, 1, 0, "1")));
        verify(repository, never()).insert(any());
    }

    @Test
    @DisplayName("空 body / 超过 64 KB / 非 JSON：400")
    void rejectsBadBody() {
        assertCode("400", () -> service.record("order-service", null, null));
        assertCode("400", () -> service.record("order-service", null, "  "));
        assertCode("400", () -> service.record("order-service", null, "{\"ok\": true, \"pad\": \"" + "x".repeat(70 * 1024) + "\"}"));
        assertCode("400", () -> service.record("order-service", null, "not-json"));
        verify(repository, never()).insert(any());
    }

    @Test
    @DisplayName("缺 ok / 缺 assertions.failed：400（判断不了结论的报告不存）")
    void rejectsIncompleteReport() {
        assertCode("400", () -> service.record("order-service", null, "{\"finishedAt\":\"2026-12-13T12:00:00Z\",\"assertions\":{\"passed\":1,\"failed\":0}}"));
        assertCode("400", () -> service.record("order-service", null, "{\"finishedAt\":\"2026-12-13T12:00:00Z\",\"ok\":true,\"assertions\":{\"passed\":1}}"));
        verify(repository, never()).insert(any());
    }

    @Test
    @DisplayName("finishedAt 缺或不是 ISO：400；startedAt 可缺")
    void validatesTimestamps() {
        assertCode("400", () -> service.record("order-service", null, "{\"ok\":true,\"assertions\":{\"passed\":1,\"failed\":0}}"));
        assertCode("400", () -> service.record("order-service", null, "{\"finishedAt\":\"2026-12-13 12:00\",\"ok\":true,\"assertions\":{\"passed\":1,\"failed\":0}}"));

        ReleaseRecord record = service.record("order-service", null, "{\"finishedAt\":\"2026-12-13T12:00:00Z\",\"ok\":true,\"assertions\":{\"failed\":0}}");
        assertNull(record.startedAt());
        assertEquals(0, record.passed());
    }

    @Test
    @DisplayName("计数为负按 0 存：计数不该让整份报告丢掉")
    void clampsNegativeCounts() {
        ReleaseRecord record = service.record("order-service", null, report(false, -3, -1, "1"));

        assertEquals(0, record.passed());
        assertEquals(0, record.failed());
        assertFalse(record.ok());
    }

    @Test
    @DisplayName("没有记录：404")
    void latestMissing() {
        when(repository.findLatestDetail("order-service", null)).thenReturn(Optional.empty());

        assertCode("404", () -> service.latest("order-service"));
    }

    @Test
    @DisplayName("latest 不传 application 走全局最近一条")
    void latestWithoutApplication() {
        ReleaseRecordDetail record = new ReleaseRecordDetail(7L, "order-service", ReleaseRecord.KIND_RELEASE, null,
                Instant.now(), true, "r", "1", 1, 0, null, null, null, null, null, null, Instant.now(), null, null,
                "{}");
        when(repository.findLatestDetail(null, null)).thenReturn(Optional.of(record));

        assertEquals(record, service.latest(" "));
    }

    @Test
    @DisplayName("latest 按环境筛：只查这个集群的最近一条")
    void latestFiltersByEnvironment() {
        ReleaseRecordDetail prod = new ReleaseRecordDetail(7L, "order-service", ReleaseRecord.KIND_RELEASE, null,
                Instant.now(), true, "r", "1", 1, 0, null, null, null, null, null, null, Instant.now(), null, null,
                "{}");
        when(repository.findLatestDetail("order-service", "athena-prod")).thenReturn(Optional.of(prod));

        assertEquals(prod, service.latest("order-service", "athena-prod"));
        verify(repository).findLatestDetail("order-service", "athena-prod");
        verify(repository, never()).findLatestDetail("order-service", null);
    }

    @Test
    @DisplayName("latest 的环境值也受上限与字符集约束：空串不过滤，超长与控制字符 400")
    void latestRejectsBadEnvironment() {
        when(repository.findLatestDetail(any(), any())).thenReturn(Optional.empty());

        assertCode("404", () -> service.latest("order-service", "  "));
        verify(repository).findLatestDetail("order-service", null);

        assertCode("400", () -> service.latest("order-service", "a".repeat(121)));
        assertCode("400", () -> service.latest("order-service", "athena" + (char) 0 + "prod"));
    }

    @Test
    @DisplayName("ticketPath：缺省为 null，合法值原样落库，超长与含换行 400")
    void validatesTicketPath() {
        ReleaseRecord without = service.record("order-service", "  ", report(true, 1, 0, "1"));
        assertNull(without.ticketPath());

        ReleaseRecord with = service.record("order-service", " logs/release-order-service.md ",
                report(true, 1, 0, "1"));
        assertEquals("logs/release-order-service.md", with.ticketPath());

        assertCode("400", () -> service.record("order-service", "p".repeat(513), report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", "logs/a\nb.md", report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", "logs/a\tb.md", report(true, 1, 0, "1")));
    }

    @Test
    @DisplayName("落库的 ReleaseRecordWrite 也带 ticketPath：库里有指针才能回查")
    void writeCarriesTicketPath() {
        service.record("order-service", "logs/release-order-service.md", report(true, 2, 0, "1"));

        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository).insert(captor.capture());
        assertEquals("logs/release-order-service.md", captor.getValue().ticketPath());
    }

    @Test
    @DisplayName("image / revision：缺省为 null，合法值原样落库与回显")
    void recordsImageAndRevision() {
        ReleaseRecord without = service.record("order-service", null, null, null, report(true, 1, 0, "1"));
        assertNull(without.imageTag());
        assertNull(without.revision());

        ReleaseRecord with = service.record("order-service", null,
                " registry/athena/order:1.4.0 ", " 42 ", report(true, 1, 0, "1"));
        assertEquals("registry/athena/order:1.4.0", with.imageTag());
        assertEquals("42", with.revision());
    }

    @Test
    @DisplayName("image / revision：超长与含控制字符 400，不落库")
    void validatesImageAndRevision() {
        assertCode("400", () -> service.record("order-service", null, "i".repeat(513), null,
                report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, "a\nb:1.0", null,
                report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, "4".repeat(65),
                report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, "42\n43",
                report(true, 1, 0, "1")));
    }

    @Test
    @DisplayName("operator：缺省与空白都落 null，合法值原样落库与回显，回滚单同样带")
    void recordsOperator() {
        ReleaseRecord without = service.record("order-service", null, null, null, null, report(true, 1, 0, "1"));
        assertNull(without.operator(), "老调用方不传就该是 null，不能变成空串");

        ReleaseRecord blank = service.record("order-service", null, null, null, "  ", report(true, 1, 0, "1"));
        assertNull(blank.operator(), "空白当没给");

        ReleaseRecord with = service.record("order-service", null, null, null, " zhang.san ",
                report(true, 1, 0, "1"));
        assertEquals("zhang.san", with.operator());

        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository, times(3)).insert(captor.capture());
        assertNull(captor.getAllValues().get(0).operator(), "不传就该落 null");
        assertEquals("zhang.san", captor.getAllValues().get(2).operator(), "落库的那份也要有，不然 history 里看不到人");

        ReleaseRecord rollback = service.recordRollback("order-service", null, "41", null, null, "zhang.san");
        assertEquals("zhang.san", rollback.operator());
    }

    @Test
    @DisplayName("operator：超 128 与含控制字符 400，不落库")
    void validatesOperator() {
        assertCode("400", () -> service.record("order-service", null, null, null, "o".repeat(129),
                report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, null, "zhang\nsan",
                report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, null, "zhang\tsan",
                report(true, 1, 0, "1")));
        verify(repository, never()).insert(any(ReleaseRecordWrite.class));
    }

    @Test
    @DisplayName("environment / trigger：缺省落 null，合法值原样落库与回显，回滚单同样带")
    void recordsEnvironmentAndTrigger() {
        ReleaseRecord without = service.record("order-service", null, null, null, null, null, null,
                report(true, 1, 0, "1"));
        assertNull(without.environment(), "老调用方不传就该是 null，不能变成空串");
        assertNull(without.trigger());

        ReleaseRecord with = service.record("order-service", null, null, null, null, " athena-prod ",
                " ci/gitlab#1234 ", report(true, 1, 0, "1"));
        assertEquals("athena-prod", with.environment());
        assertEquals("ci/gitlab#1234", with.trigger(), "带 # 的照样存：转义是调用方拼 URL 时的事");

        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository, times(2)).insert(captor.capture());
        assertNull(captor.getAllValues().get(0).environment(), "不传就该落 null");
        assertEquals("athena-prod", captor.getAllValues().get(1).environment(),
                "落库的那份也要有，不然 history 里按环境筛不出来");
        assertEquals("ci/gitlab#1234", captor.getAllValues().get(1).trigger());

        ReleaseRecord rollback = service.recordRollback("order-service", null, "41", null, null, null,
                "athena-staging", "cron");
        assertEquals("athena-staging", rollback.environment());
        assertEquals("cron", rollback.trigger());
    }

    @Test
    @DisplayName("environment / trigger：超列宽与含控制字符 400，不落库")
    void validatesEnvironmentAndTrigger() {
        assertCode("400", () -> service.record("order-service", null, null, null, null,
                "e".repeat(ReleaseReportService.MAX_ENVIRONMENT_LENGTH + 1), null, report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, null, null, null,
                "t".repeat(ReleaseReportService.MAX_TRIGGER_LENGTH + 1), report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, null, null, "athena\nprod", null,
                report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, null, null, null, "ci\trun",
                report(true, 1, 0, "1")));
        verify(repository, never()).insert(any(ReleaseRecordWrite.class));
    }

    @Test
    @DisplayName("history：环境与触发两个条件都往下透传，trim 之后才交出去")
    void historyPassesEnvironmentAndTrigger() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        assertTrue(service.history("order-service", 5, null, null, null, null,
                " athena-prod ", " ci/gitlab#1234 ").isEmpty());
        verify(repository).findHistory("order-service", null, null, 5, null, null,
                "athena-prod", "ci/gitlab#1234", null);

        assertCode("400", () -> service.history("order-service", 5, null, null, null, null,
                "x".repeat(ReleaseReportService.MAX_ENVIRONMENT_LENGTH + 1), null));
    }

    @Test
    @DisplayName("回滚记录也带 image / revision：一个回答「现在跑什么」，一个回答「第几次」")
    void rollbackCarriesImageAndRevision() {
        ReleaseRecord record = service.recordRollback("order-service", null, "41",
                "registry/athena/order:1.3.9", "43");

        assertEquals("registry/athena/order:1.3.9", record.imageTag());
        assertEquals("43", record.revision());

        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository).insert(captor.capture());
        ReleaseRecordWrite write = captor.getValue();
        assertEquals("registry/athena/order:1.3.9", write.imageTag());
        assertEquals("43", write.revision());
        assertTrue(write.reportJson().contains("\"rolledBackTo\":\"41\""), write.reportJson());
    }

    @Test
    @DisplayName("回滚单落库后把目标版本交给指标层核对：没给版本时传 null（不查）")
    void rollbackTargetIsChecked() {
        service.recordRollback("order-service", null, "41");
        verify(metrics).checkRollbackTarget(any(ReleaseRecord.class), eq("41"));

        clearInvocations(metrics);
        service.recordRollback("order-service", null, "  ");
        verify(metrics).checkRollbackTarget(any(ReleaseRecord.class), isNull());
    }

    @Test
    @DisplayName("stats：环境透传到四条查询，空白当没给，超长 400")
    void statsFiltersByEnvironment() {
        when(repository.countByApplication(any(), any(), any())).thenReturn(List.of());
        when(repository.findLatestInWindow(any(), any(), any())).thenReturn(List.of());
        when(repository.findImageRuns(any(), any(), any())).thenReturn(List.of());
        when(repository.findRollbackRuns(any(), any(), any())).thenReturn(List.of());

        service.stats("order-service", 7, " athena-prod ");
        verify(repository).countByApplication(eq("order-service"), any(), eq("athena-prod"));
        verify(repository).findLatestInWindow(eq("order-service"), any(), eq("athena-prod"));
        verify(repository).findImageRuns(eq("order-service"), any(), eq("athena-prod"));
        verify(repository).findRollbackRuns(eq("order-service"), any(), eq("athena-prod"));

        clearInvocations(repository);
        service.stats("order-service", 7, "   ");
        verify(repository).countByApplication(eq("order-service"), any(), isNull());

        assertCode("400", () -> service.stats("order-service", 7,
                "e".repeat(ReleaseReportService.MAX_ENVIRONMENT_LENGTH + 1)));
    }

    @Test
    @DisplayName("operator-stats：环境同样透传，与 stats 一个口径")
    void operatorStatsFiltersByEnvironment() {
        when(repository.countByOperator(any(), any(), any())).thenReturn(List.of());

        service.operatorStats("order-service", 7, null, " athena-staging ");
        verify(repository).countByOperator(eq("order-service"), any(), eq("athena-staging"));

        assertCode("400", () -> service.operatorStats("order-service", 7, null,
                "e".repeat(ReleaseReportService.MAX_ENVIRONMENT_LENGTH + 1)));
    }

    @Test
    @DisplayName("统计：次数与「最后一条」按服务合并，成功率两位小数，回滚最后一条也算好")
    void mergesCountsWithLatest() {
        ReleaseStatsItem twiceOneFailed = new ReleaseStatsItem("order-service", 3, 1, 1, 0, 0, null, null, 0.0d,
                null, true, null);
        when(repository.countByApplication(any(), any(), any())).thenReturn(List.of(twiceOneFailed));
        when(repository.findLatestInWindow(any(), any(), any())).thenReturn(List.of(
                new ReleaseRecord(2L, "order-service", ReleaseRecord.KIND_ROLLBACK, null,
                        Instant.parse("2026-12-14T03:00:00Z"), true, null, null, 0, 0, null, null, null, null, null,
                        null, Instant.parse("2026-12-14T03:00:01Z")),
                new ReleaseRecord(1L, "order-service", ReleaseRecord.KIND_RELEASE, null,
                        Instant.parse("2026-12-14T02:00:00Z"), false, null, null, 0, 8, null, null, null, null, null,
                        null, Instant.parse("2026-12-14T02:00:01Z"))));

        List<ReleaseStatsItem> rows = service.stats("order-service", 7);

        assertEquals(1, rows.size());
        ReleaseStatsItem row = rows.get(0);
        assertEquals(3, row.releases());
        assertEquals(1, row.failed());
        assertEquals(1, row.rollbacks());
        assertEquals(0.67d, row.successRate(), "3 次发布 1 次失败 = 0.67");
        assertEquals(0, row.reboots(), "没有镜像明细时是 0，不是 null");
        assertEquals(ReleaseRecord.KIND_ROLLBACK, row.lastKind(), "最后一条是回滚");
        assertTrue(row.lastOk(), "回滚记录算「好」：它表示已经撤了");
        assertEquals(Instant.parse("2026-12-14T03:00:00Z"), row.lastFinishedAt());
    }

    @Test
    @DisplayName("统计：没有明细时最后一条留空；没有发布时成功率是 0 不是 1")
    void handlesEmptyDetail() {
        when(repository.countByApplication(any(), any(), any())).thenReturn(List.of(
                new ReleaseStatsItem("point-service", 0, 0, 2, 0, 0, null, null, 0.0d, null, true, null)));
        when(repository.findLatestInWindow(any(), any(), any())).thenReturn(List.of());

        ReleaseStatsItem row = service.stats(null, 1).get(0);

        assertEquals(0.0d, row.successRate());
        assertNull(row.lastKind());
        assertNull(row.lastFinishedAt());
        assertTrue(row.lastOk());
    }

    @Test
    @DisplayName("reboots：相邻两次同镜像才算（A A A→2、A B A→0），跨服务不串，空镜像跳过")
    void countsReboots() {
        assertEquals(2, ReleaseReportService.countReboots(List.of(
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("order-service", "A"))).get("order-service"));

        assertNull(ReleaseReportService.countReboots(List.of(
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("order-service", "B"),
                new ReleaseImageRun("order-service", "A"))).get("order-service"), "换过版本就不算");

        // 跨服务不串：order 的最后一条与 point 的第一条哪怕同镜像也不相邻
        assertEquals(1, ReleaseReportService.countReboots(List.of(
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("point-service", "A"),
                new ReleaseImageRun("point-service", "A"))).get("point-service"));
        assertNull(ReleaseReportService.countReboots(List.of(
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("point-service", "A"))).get("point-service"));

        // 空镜像不参与比较：A、null、A 不是「相邻两次同镜像」
        assertTrue(ReleaseReportService.countReboots(List.of(
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("order-service", null),
                new ReleaseImageRun("order-service", "A"))).isEmpty());
    }

    @Test
    @DisplayName("统计里带上 reboots：按服务取，没记录的服务是 0")
    void statsCarriesReboots() {
        when(repository.countByApplication(any(), any(), any())).thenReturn(List.of(
                new ReleaseStatsItem("order-service", 3, 0, 0, 0, 0, null, null, 0.0d, null, true, null),
                new ReleaseStatsItem("point-service", 1, 0, 0, 0, 0, null, null, 0.0d, null, true, null)));
        when(repository.findLatestInWindow(any(), any(), any())).thenReturn(List.of());
        when(repository.findImageRuns(any(), any(), any())).thenReturn(List.of(
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("order-service", "A"),
                new ReleaseImageRun("point-service", "B")));

        List<ReleaseStatsItem> rows = service.stats(null, 7);

        assertEquals(2, rows.get(0).reboots(), "order 三次同镜像 = 2");
        assertEquals(0, rows.get(1).reboots(), "point 只有一条 = 0");
    }

    @Test
    @DisplayName("回滚存活：取平均与最久，跨服务不串，配不上前一版与负间隔都跳过")
    void countsRollbackGaps() {
        Map<String, ReleaseReportService.RollbackGaps> gaps = ReleaseReportService.countRollbackGaps(List.of(
                // order：活了 10 分钟与 30 分钟
                new ReleaseRollbackRun("order-service", Instant.parse("2026-12-14T02:10:00Z"),
                        Instant.parse("2026-12-14T02:00:00Z")),
                new ReleaseRollbackRun("order-service", Instant.parse("2026-12-14T03:30:00Z"),
                        Instant.parse("2026-12-14T03:00:00Z")),
                // point：活了 1440 分钟（一天）
                new ReleaseRollbackRun("point-service", Instant.parse("2026-12-14T00:00:00Z"),
                        Instant.parse("2026-12-13T00:00:00Z"))));

        assertEquals(2, gaps.get("order-service").samples());
        assertEquals(20.0d, gaps.get("order-service").avgMinutes(), "10 与 30 平均 20");
        assertEquals(30.0d, gaps.get("order-service").maxMinutes(), "最久的是 30 分钟");
        assertEquals(1, gaps.get("point-service").samples(), "跨服务不串");
        assertEquals(1440.0d, gaps.get("point-service").avgMinutes());
    }

    @Test
    @DisplayName("回滚存活：配不上前一版、或时间被补传弄反了，都不进样本；一个样本都没有时是 null 不是 0")
    void skipsUnusableRollbackGaps() {
        assertTrue(ReleaseReportService.countRollbackGaps(List.of(
                new ReleaseRollbackRun("order-service", Instant.parse("2026-12-14T02:10:00Z"), null),
                new ReleaseRollbackRun("order-service", Instant.parse("2026-12-14T02:00:00Z"),
                        Instant.parse("2026-12-14T03:00:00Z")))).isEmpty(),
                "配不上的是「这版之前没发过」，倒过来的是坏时间，都不能算成 0 分钟");

        assertNull(ReleaseReportService.RollbackGaps.EMPTY.avgMinutes(), "没样本就是 null");
        assertNull(ReleaseReportService.RollbackGaps.EMPTY.maxMinutes());
        assertEquals(0, ReleaseReportService.RollbackGaps.EMPTY.samples());
    }

    @Test
    @DisplayName("统计里带上回滚存活：按服务取，没有样本的服务是 0 与 null")
    void statsCarriesRollbackGaps() {
        when(repository.countByApplication(any(), any(), any())).thenReturn(List.of(
                new ReleaseStatsItem("order-service", 3, 0, 2, 0, 0, null, null, 0.0d, null, true, null),
                new ReleaseStatsItem("point-service", 1, 0, 1, 0, 0, null, null, 0.0d, null, true, null)));
        when(repository.findRollbackRuns(any(), any(), any())).thenReturn(List.of(
                new ReleaseRollbackRun("order-service", Instant.parse("2026-12-14T02:10:00Z"),
                        Instant.parse("2026-12-14T02:00:00Z")),
                new ReleaseRollbackRun("order-service", Instant.parse("2026-12-14T03:30:00Z"),
                        Instant.parse("2026-12-14T03:00:00Z")),
                // point 这张回滚单之前一版都没发过：进 rollbacks，不进样本
                new ReleaseRollbackRun("point-service", Instant.parse("2026-12-14T00:00:00Z"), null)));

        List<ReleaseStatsItem> rows = service.stats(null, 7);

        assertEquals(2, rows.get(0).rollbackSamples());
        assertEquals(20.0d, rows.get(0).avgRollbackAfterMinutes());
        assertEquals(30.0d, rows.get(0).maxRollbackAfterMinutes());
        assertEquals(0, rows.get(1).rollbackSamples());
        assertNull(rows.get(1).avgRollbackAfterMinutes(), "没样本是 null，不是 0");
        assertEquals(1, rows.get(1).rollbacks(), "次数照旧算它一次");
    }

    @Test
    @DisplayName("版本台账：同 tag 合成一行（首次/末次/最近一次结论），跨服务不串，空镜像跳过，按末次时间倒序")
    void mergesVersionsByImage() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "38", "order:1.3.0"),
                new ReleaseVersionEntry("order-service", "39", "order:1.3.1"),
                // 同一镜像发了两次、占了两个 revision：位次不能把 1.4.0 自己算成「前面还有一个版本」
                new ReleaseVersionEntry("order-service", "40", "order:1.4.0"),
                new ReleaseVersionEntry("order-service", "41", "order:1.4.0"),
                new ReleaseVersionEntry("point-service", "7", "order:1.4.0")));
        when(repository.findVersionRuns(any(), any())).thenReturn(List.of(
                new ReleaseVersionRun("order-service", "order:1.4.0", "40", false,
                        Instant.parse("2026-12-13T01:00:00Z")),
                new ReleaseVersionRun("order-service", "order:1.4.0", "41", true,
                        Instant.parse("2026-12-13T02:00:00Z")),
                new ReleaseVersionRun("point-service", "order:1.4.0", "7", true,
                        Instant.parse("2026-12-13T03:00:00Z")),
                new ReleaseVersionRun("order-service", null, "42", true,
                        Instant.parse("2026-12-13T04:00:00Z"))));

        List<ReleaseVersionItem> rows = service.versions(null, 7);

        assertEquals(2, rows.size(), "同名 tag 在两个服务里是两行，空镜像不进来：" + rows);
        assertEquals("point-service", rows.get(0).application(), "末次时间倒序：point 在 03:00 最后");
        ReleaseVersionItem order = rows.get(1);
        assertEquals("order:1.4.0", order.imageTag());
        assertEquals(2, order.releases());
        assertEquals(1, order.failed());
        assertEquals(Instant.parse("2026-12-13T01:00:00Z"), order.firstFinishedAt());
        assertEquals(Instant.parse("2026-12-13T02:00:00Z"), order.lastFinishedAt());
        assertTrue(order.lastOk(), "最近一次是成功的");
        assertEquals("41", order.lastRevision(), "revision 取最近一次的，可直接喂 --rolled-back-to");
        // 1.4.0 前面有 1.3.0、1.3.1 两个版本；同镜像重发占的 r41 不多占一位（按 revision 编号会是 3）
        assertEquals(2, order.earlier(), "还能再退 2 个版本");
        assertEquals(0, rows.get(0).earlier(), "point 在自己服务里也是第一版，位次各算各的");
    }

    @Test
    @DisplayName("还能再退几个：重发不发新版本、台账里没这版就是 null、服务之间位次不串")
    void leavesEarlierNullWhenUnknown() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "38", "order:1.3.0"),
                new ReleaseVersionEntry("order-service", "39", "order:1.4.0"),
                // 同一个镜像重发一次：占了一个新 revision，但不是新版本，不能让后面的版本往后挪
                new ReleaseVersionEntry("order-service", "40", "order:1.4.0"),
                new ReleaseVersionEntry("other-service", "9", "other:2.0.0")));
        when(repository.findVersionRuns(any(), any())).thenReturn(List.of(
                new ReleaseVersionRun("order-service", "order:1.4.0", "40", true,
                        Instant.parse("2026-12-13T01:00:00Z")),
                // 台账里没有这个镜像（别人手工滚上去又撤回来的）：算不出，不能写 0
                new ReleaseVersionRun("order-service", "order:9.9.9", "41", true,
                        Instant.parse("2026-12-13T02:00:00Z")),
                // other-service 这个镜像在自己服务里位次 0，不能被 order 的序列算成 1
                new ReleaseVersionRun("other-service", "other:2.0.0", "9", true,
                        Instant.parse("2026-12-13T03:00:00Z"))));

        List<ReleaseVersionItem> rows = service.versions(null, 7);

        assertEquals(3, rows.size(), rows.toString());
        assertEquals("other-service", rows.get(0).application(), "末次时间倒序");
        assertEquals(0, rows.get(0).earlier(), "位次按服务各算各的");
        assertNull(rows.get(1).earlier(), "台账里查不到这版：null，不能写 0");
        assertEquals(1, rows.get(2).earlier(), "1.4.0 前面只发了 1.3.0；重发的那次不算一版");
    }

    @Test
    @DisplayName("版本台账按环境筛：只这个集群的行，位次也按这个集群编")
    void versionsFiltersByEnvironment() {
        // 位次只按 athena-prod 编：staging 发过的 1.3.0 不占格，prod 的 1.4.0 前面只有 1.3.9 一个
        when(repository.findReleaseSequence(null, "athena-prod")).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "50", "order:1.3.9"),
                new ReleaseVersionEntry("order-service", "51", "order:1.4.0")));
        when(repository.findVersionRuns(eq("order-service"), any(), eq("athena-prod"))).thenReturn(List.of(
                new ReleaseVersionRun("order-service", "order:1.4.0", "51", true,
                        Instant.parse("2026-12-13T02:00:00Z"))));

        List<ReleaseVersionItem> rows = service.versions("order-service", 7, "athena-prod");

        assertEquals(1, rows.size(), rows.toString());
        assertEquals(1, rows.get(0).releases(), "不是两台机器合起来的 2 次");
        assertEquals(1, rows.get(0).earlier(), "位次按同环境的序列算");
        verify(repository).findReleaseSequence(null, "athena-prod");
        verify(repository, never()).findReleaseSequence();
        verify(repository, never()).findVersionRuns(any(), any());
    }

    @Test
    @DisplayName("版本台账的环境值也受上限与字符集约束：空串不过滤，超长与控制字符 400")
    void versionsRejectsBadEnvironment() {
        when(repository.findVersionRuns(any(), any(), any())).thenReturn(List.of());

        service.versions(null, 7, "  ");
        verify(repository, never()).findReleaseSequence(null, "  ");

        assertCode("400", () -> service.versions(null, 7, "a".repeat(121)));
        assertCode("400", () -> service.versions(null, 7, "athena" + (char) 0 + "prod"));
    }

    @Test
    @DisplayName("版本台账窗口：null/0/负数按 7 天，超上限夹到 30 天；application 照常校验")
    void clampsVersionDays() {
        when(repository.findVersionRuns(any(), any())).thenReturn(List.of());
        ArgumentCaptor<Instant> captor = ArgumentCaptor.forClass(Instant.class);

        assertTrue(service.versions(null, null).isEmpty());
        service.versions(null, 0);
        service.versions(null, -3);
        service.versions(null, 999);
        verify(repository, times(4)).findVersionRuns(isNull(), captor.capture());

        Instant now = Instant.now();
        Instant week = captor.getAllValues().get(0);
        Instant capped = captor.getAllValues().get(3);
        assertTrue(!week.isAfter(now.minus(Duration.ofDays(7)).plusSeconds(5)), "默认 7 天：" + week);
        assertTrue(!capped.isAfter(now.minus(Duration.ofDays(30)).plusSeconds(5)), "超上限夹到 30 天：" + capped);

        assertCode("400", () -> service.versions("order service", 7));
    }

    @Test
    @DisplayName("统计窗口：null/0/负数按 7 天，超上限夹到 30 天；application 照常校验")
    void clampsStatsDays() {
        when(repository.countByApplication(any(), any(), any())).thenReturn(List.of());
        when(repository.findLatestInWindow(any(), any(), any())).thenReturn(List.of());

        ArgumentCaptor<Instant> captor = ArgumentCaptor.forClass(Instant.class);
        Instant before = Instant.now();
        service.stats(null, null);
        service.stats(null, 0);
        service.stats(null, -1);
        service.stats(null, 90);

        verify(repository, times(4)).countByApplication(isNull(), captor.capture(), isNull());
        List<Instant> values = captor.getAllValues();
        for (int i = 0; i < 3; i++) {
            assertTrue(!values.get(i).isAfter(before.minus(Duration.ofDays(7)).plusSeconds(5))
                            && !values.get(i).isBefore(before.minus(Duration.ofDays(7)).minusSeconds(60)),
                    "null/0/负数都是 7 天窗：" + values.get(i));
        }
        assertTrue(!values.get(3).isAfter(before.minus(Duration.ofDays(30)).plusSeconds(5))
                        && !values.get(3).isBefore(before.minus(Duration.ofDays(30)).minusSeconds(60)),
                "超上限夹到 30 天：" + values.get(3));

        assertCode("400", () -> service.stats("order service", 7));
    }

    @Test
    @DisplayName("回滚目标核对率：命中的算 known、查不到的算 unknown、没填的单子只进 rollbacks")
    void rollbackTargetsCountsHitAndMiss() {
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "7", Instant.parse("2026-12-17T06:00:00Z"), null, null),
                new ReleaseRollbackTarget("order-service", "41", Instant.parse("2026-12-17T07:00:00Z"), null, null),
                new ReleaseRollbackTarget("order-service", null, Instant.parse("2026-12-17T08:00:00Z"), null, null)));
        when(repository.hasReleaseWithVersion("order-service", "7")).thenReturn(true);
        when(repository.hasReleaseWithVersion("order-service", "41")).thenReturn(false);

        List<ReleaseRollbackTargetStatsItem> rows = service.rollbackTargets(null, 7);

        assertEquals(1, rows.size());
        ReleaseRollbackTargetStatsItem row = rows.get(0);
        assertEquals("order-service", row.application());
        assertEquals(3, row.rollbacks(), "没填目标的单子也是撤过一次，算进 rollbacks");
        assertEquals(2, row.checked(), "只有填了目标的两次真的核对过");
        assertEquals(1, row.known());
        assertEquals(1, row.unknown());
        assertEquals(1, row.unfilled(), "没填目标那张单独计数，不许混进 unknown（那是「填了查不到」）");
        assertEquals(0.5d, row.hitRate(), "核对两次命中一次 = 0.5");
        assertEquals(Instant.parse("2026-12-17T07:00:00Z"), row.lastUnknownAt(),
                "最近一次查不到是 07:00 那张（08:00 那张没填，不算）");
        assertEquals(Instant.parse("2026-12-17T08:00:00Z"), row.lastUnfilledAt(),
                "没填那张的时间单独记：unfilled 说明漏了多少，这个说明还在不在漏");
    }

    @Test
    @DisplayName("回滚目标按环境筛：别人的漏填不算你的核对率，跨度位次也按这个集群编")
    void rollbackTargetsFiltersByEnvironment() {
        // 目标填的是 revision（`--rolled-back-to` 两种写法都认，这里用 revision 走位次表）
        when(repository.findRollbackTargets(eq("order-service"), any(), eq("athena-prod"))).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "50", Instant.parse("2026-12-17T07:00:00Z"),
                        "51", "registry/athena/order:1.4.0")));
        // 位次只按 athena-prod 编：1.4.0 是第 1 位、1.3.0 是第 0 位 → 退一版
        when(repository.findReleaseSequence(null, "athena-prod")).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "50", "registry/athena/order:1.3.0"),
                new ReleaseVersionEntry("order-service", "51", "registry/athena/order:1.4.0")));
        when(repository.hasReleaseWithVersion("order-service", "50")).thenReturn(true);

        ReleaseRollbackTargetStatsItem row =
                service.rollbackTargets("order-service", 7, "athena-prod").get(0);

        assertEquals(1, row.rollbacks(), "staging 那次不算进来");
        assertEquals(1, row.checked());
        assertEquals(0, row.unfilled(), "别的集群漏填不该算到这张表上");
        assertEquals(1, row.known());
        assertEquals(1.0d, row.hitRate());
        assertEquals(1, row.maxHops(), "退到上一版 = 1 个位次");
        verify(repository).findReleaseSequence(null, "athena-prod");
        verify(repository, never()).findRollbackTargets(any(), any());
        verify(repository, never()).findReleaseSequence();
    }

    @Test
    @DisplayName("同一个目标版本被回滚两次：只查一次库（去重后按版本核对）")
    void rollbackTargetsQueriesEachVersionOnce() {
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "7", Instant.parse("2026-12-17T06:00:00Z"), null, null),
                new ReleaseRollbackTarget("order-service", "7", Instant.parse("2026-12-17T07:00:00Z"), null, null)));
        when(repository.hasReleaseWithVersion("order-service", "7")).thenReturn(true);

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(2, row.checked());
        assertEquals(2, row.known());
        assertEquals(1.0d, row.hitRate());
        verify(repository, times(1)).hasReleaseWithVersion("order-service", "7");
    }

    @Test
    @DisplayName("一张单子都没填目标：核对数是 0、命中率是 null（不是 0，0 是「全没命中」）")
    void rollbackTargetsWithoutTargetHasNoRate() {
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", null, Instant.parse("2026-12-17T06:00:00Z"), null, null)));

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(1, row.rollbacks());
        assertEquals(0, row.checked());
        assertEquals(0, row.known());
        assertEquals(0, row.unknown());
        assertEquals(1, row.unfilled(), "一张没填就是 unfilled=1");
        assertEquals(Instant.parse("2026-12-17T06:00:00Z"), row.lastUnfilledAt());
        assertNull(row.hitRate(), "没有核对过就没有命中率");
        assertNull(row.lastUnknownAt());
        verify(repository, never()).hasReleaseWithVersion(any(), any());
    }

    @Test
    @DisplayName("多张没填：lastUnfilledAt 取最近一张，与最近一次查不到的时间各记各的")
    void rollbackTargetsCarriesLastUnfilledAt() {
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", null, Instant.parse("2026-12-17T03:00:00Z"), null, null),
                new ReleaseRollbackTarget("order-service", "41", Instant.parse("2026-12-17T05:00:00Z"), null, null),
                new ReleaseRollbackTarget("order-service", null, Instant.parse("2026-12-17T09:00:00Z"), null, null)));
        when(repository.hasReleaseWithVersion("order-service", "41")).thenReturn(false);

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(2, row.unfilled(), "03:00 与 09:00 两张都没填");
        assertEquals(Instant.parse("2026-12-17T09:00:00Z"), row.lastUnfilledAt(), "取最近那张没填的");
        assertEquals(Instant.parse("2026-12-17T05:00:00Z"), row.lastUnknownAt(),
                "查不到的时间不被「没填」那张顶掉");
    }

    @Test
    @DisplayName("核对率按「查不到的次数」倒序：最不可信的服务排最前，相等时按名字")
    void rollbackTargetsSortsByUnknown() {
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("a-good", "7", Instant.parse("2026-12-17T06:00:00Z"), null, null),
                new ReleaseRollbackTarget("b-worse", "91", Instant.parse("2026-12-17T07:00:00Z"), null, null),
                new ReleaseRollbackTarget("b-worse", "92", Instant.parse("2026-12-17T07:30:00Z"), null, null)));
        when(repository.hasReleaseWithVersion("a-good", "7")).thenReturn(true);

        List<ReleaseRollbackTargetStatsItem> rows = service.rollbackTargets(null, 7);

        assertEquals(2, rows.size());
        assertEquals("b-worse", rows.get(0).application(), "两次查不到的排前面");
        assertEquals(2, rows.get(0).unknown());
        assertEquals(0.0d, rows.get(0).hitRate(), "一次都没命中是 0");
        assertEquals("a-good", rows.get(1).application());
    }

    @Test
    @DisplayName("回滚跨度：从第 4 版撤到第 2 版是 2，撤到第 3 版是 1，取窗口内最大的那次")
    void rollbackTargetsCarriesMaxHops() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "61", "registry/athena/order:1.0.0"),
                new ReleaseVersionEntry("order-service", "62", "registry/athena/order:1.1.0"),
                new ReleaseVersionEntry("order-service", "63", "registry/athena/order:1.2.0"),
                new ReleaseVersionEntry("order-service", "64", "registry/athena/order:1.3.0")));
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "62", Instant.parse("2026-12-17T06:00:00Z"),
                        "64", "registry/athena/order:1.3.0"),
                new ReleaseRollbackTarget("order-service", "63", Instant.parse("2026-12-17T07:00:00Z"),
                        "64", null)));
        when(repository.hasReleaseWithVersion(any(), any())).thenReturn(true);

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(2, row.maxHops(), "64 撤到 62 跳过一版 63，跨度是 2；取最大而不是最后一次");
    }

    @Test
    @DisplayName("回滚跨度：滚回一个没发过的版本、或没填目标，都算不出来（null 而不是 0）")
    void rollbackTargetsHopsNullWhenUnknown() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "64", "registry/athena/order:1.3.0")));
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "99", Instant.parse("2026-12-17T06:00:00Z"),
                        "64", null),
                new ReleaseRollbackTarget("order-service", null, Instant.parse("2026-12-17T07:00:00Z"),
                        "64", null)));

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertNull(row.maxHops(), "两端对不上就没有跨度；0 是「原地回滚同一版」的意思");
    }

    @Test
    @DisplayName("回滚跨度按版本位次算：同一版发了两次只占一个位次，不是按发布条数")
    void rollbackTargetsHopsCountsVersionsNotPublishes() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "61", "registry/athena/order:1.0.0"),
                new ReleaseVersionEntry("order-service", "62", "registry/athena/order:1.1.0"),
                new ReleaseVersionEntry("order-service", "62", "registry/athena/order:1.1.0"),
                new ReleaseVersionEntry("order-service", "63", "registry/athena/order:1.2.0")));
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "61", Instant.parse("2026-12-17T06:00:00Z"),
                        "63", null)));
        when(repository.hasReleaseWithVersion(any(), any())).thenReturn(true);

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(2, row.maxHops(), "序列是 61/62/63 三个版本（62 发了两次仍是一版），63 撤到 61 是 2");
    }

    @Test
    @DisplayName("回滚跨度：撤掉的那版按镜像 tag 也能认出来（老记录没有 revision）")
    void rollbackTargetsHopsFallsBackToImageTag() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", null, "registry/athena/order:1.0.0"),
                new ReleaseVersionEntry("order-service", null, "registry/athena/order:1.1.0"),
                new ReleaseVersionEntry("order-service", null, "registry/athena/order:1.2.0")));
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "registry/athena/order:1.0.0",
                        Instant.parse("2026-12-17T06:00:00Z"), null, "registry/athena/order:1.2.0")));
        when(repository.hasReleaseWithVersion(any(), any())).thenReturn(true);

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(2, row.maxHops(), "两列都只有镜像时按 tag 认位次");
    }

    @Test
    @DisplayName("窗口内最近一次的跨度：maxHops 取最狠的那次，lastHops 只认最后一次")
    void rollbackTargetsCarriesLastHops() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "61", "registry/athena/order:1.0.0"),
                new ReleaseVersionEntry("order-service", "62", "registry/athena/order:1.1.0"),
                new ReleaseVersionEntry("order-service", "63", "registry/athena/order:1.2.0"),
                new ReleaseVersionEntry("order-service", "64", "registry/athena/order:1.3.0")));
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "62", Instant.parse("2026-12-17T06:00:00Z"),
                        "64", null),
                new ReleaseRollbackTarget("order-service", "61", Instant.parse("2026-12-17T07:00:00Z"),
                        "64", null),
                new ReleaseRollbackTarget("order-service", "63", Instant.parse("2026-12-17T08:00:00Z"),
                        "64", null)));
        when(repository.hasReleaseWithVersion(any(), any())).thenReturn(true);

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(3, row.maxHops(), "64 撤到 61 是最狠的一次");
        assertEquals(1, row.lastHops(), "最后一次是 64 撤到 63：脚本读这个数说「刚才退了 1 版」");
    }

    @Test
    @DisplayName("最近一次没填目标版本：lastHops 是 null，不拿更早那条的值冒充")
    void rollbackTargetsLastHopsNullWhenLatestUnchecked() {
        when(repository.findReleaseSequence()).thenReturn(List.of(
                new ReleaseVersionEntry("order-service", "63", "registry/athena/order:1.2.0"),
                new ReleaseVersionEntry("order-service", "64", "registry/athena/order:1.3.0")));
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of(
                new ReleaseRollbackTarget("order-service", "63", Instant.parse("2026-12-17T06:00:00Z"),
                        "64", null),
                new ReleaseRollbackTarget("order-service", null, Instant.parse("2026-12-17T07:00:00Z"),
                        "64", null)));
        when(repository.hasReleaseWithVersion(any(), any())).thenReturn(true);

        ReleaseRollbackTargetStatsItem row = service.rollbackTargets(null, 7).get(0);

        assertEquals(1, row.maxHops(), "前一条还能算出来");
        assertNull(row.lastHops(), "刚才那次没填目标就是算不出；拿上一条的 1 充数会说错「这次退了几版」");
    }

    @Test
    @DisplayName("核对率的窗口：null/0/负数按 7 天、超上限夹到 30 天；application 照常校验且先拦后查")
    void clampsRollbackTargetsDays() {
        when(repository.findRollbackTargets(any(), any())).thenReturn(List.of());

        ArgumentCaptor<Instant> captor = ArgumentCaptor.forClass(Instant.class);
        Instant before = Instant.now();
        service.rollbackTargets(null, null);
        service.rollbackTargets(null, -3);
        service.rollbackTargets(null, 90);

        verify(repository, times(3)).findRollbackTargets(isNull(), captor.capture());
        List<Instant> values = captor.getAllValues();
        for (int i = 0; i < 2; i++) {
            assertTrue(!values.get(i).isAfter(before.minus(Duration.ofDays(7)).plusSeconds(5)),
                    "null/负数都是 7 天窗：" + values.get(i));
        }
        assertTrue(!values.get(2).isAfter(before.minus(Duration.ofDays(30)).plusSeconds(5)),
                "超上限夹到 30 天：" + values.get(2));

        assertCode("400", () -> service.rollbackTargets("order service", 7));
        verify(repository, times(3)).findRollbackTargets(any(), any());
    }

    @Test
    @DisplayName("按人统计：成功率由次数算出，字段原样透传（没记下人的一组 operator 是 null）")
    void operatorStatsCarriesSuccessRate() {
        when(repository.countByOperator(any(), any(), any())).thenReturn(List.of(
                new ReleaseOperatorCount("zhang.san", 2, 1, 0, Instant.parse("2026-12-17T03:00:00Z")),
                new ReleaseOperatorCount(null, 0, 0, 1, Instant.parse("2026-12-16T03:00:00Z"))));

        List<ReleaseOperatorStatsItem> rows = service.operatorStats(null, 7);

        assertEquals(2, rows.size());
        ReleaseOperatorStatsItem first = rows.get(0);
        assertEquals("zhang.san", first.operator());
        assertEquals(2, first.releases());
        assertEquals(1, first.failed());
        assertEquals(0, first.rollbacks());
        assertEquals(0.5d, first.successRate(), "2 次发布 1 次红 = 0.5");
        assertEquals(Instant.parse("2026-12-17T03:00:00Z"), first.lastFinishedAt());
        assertNull(rows.get(1).operator(), "不编「未记录」这类字符串，空就是 null");
        assertEquals(0.0d, rows.get(1).successRate(), "一条发布都没有时成功率是 0 不是 1");
        assertEquals(1, rows.get(1).rollbacks());
    }

    @Test
    @DisplayName("按人统计的窗口：与 stats 同一口径（null/0/负数 7 天、超 30 夹到 30），application 照常校验")
    void clampsOperatorStatsDays() {
        when(repository.countByOperator(any(), any(), any())).thenReturn(List.of());

        ArgumentCaptor<Instant> captor = ArgumentCaptor.forClass(Instant.class);
        Instant before = Instant.now();
        service.operatorStats(null, null);
        service.operatorStats(null, 0);
        service.operatorStats(null, -1);
        service.operatorStats(null, 90);

        verify(repository, times(4)).countByOperator(isNull(), captor.capture(), isNull());
        List<Instant> values = captor.getAllValues();
        for (int i = 0; i < 3; i++) {
            assertTrue(!values.get(i).isAfter(before.minus(Duration.ofDays(7)).plusSeconds(5))
                            && !values.get(i).isBefore(before.minus(Duration.ofDays(7)).minusSeconds(60)),
                    "null/0/负数都是 7 天窗：" + values.get(i));
        }
        assertTrue(!values.get(3).isAfter(before.minus(Duration.ofDays(30)).plusSeconds(5))
                        && !values.get(3).isBefore(before.minus(Duration.ofDays(30)).minusSeconds(60)),
                "超上限夹到 30 天：" + values.get(3));

        assertCode("400", () -> service.operatorStats("order service", 7));
    }

    private static boolean nearHours(Instant actual, Instant before, int hours) {
        Instant expected = before.minus(Duration.ofHours(hours));
        return !actual.isAfter(expected.plusSeconds(5)) && !actual.isBefore(expected.minusSeconds(60));
    }

    private static boolean nearDays(Instant actual, Instant before, int days) {
        return nearHours(actual, before, days * 24);
    }

    @Test
    @DisplayName("按人统计按小时给窗口：24 小时就用 24 小时；0/负数当没给回落 7 天；超上限夹到 720")
    void operatorStatsTakesHoursWindow() {
        when(repository.countByOperator(any(), any(), any())).thenReturn(List.of());

        ArgumentCaptor<Instant> captor = ArgumentCaptor.forClass(Instant.class);
        Instant before = Instant.now();
        service.operatorStats(null, null, 24);
        service.operatorStats(null, null, 0);
        service.operatorStats(null, null, -1);
        service.operatorStats(null, null, 9999);

        verify(repository, times(4)).countByOperator(isNull(), captor.capture(), isNull());
        List<Instant> values = captor.getAllValues();
        assertTrue(nearHours(values.get(0), before, 24), "24 小时窗：" + values.get(0));
        assertTrue(nearDays(values.get(1), before, 7), "0 当没给、回落 7 天：" + values.get(1));
        assertTrue(nearDays(values.get(2), before, 7), "负数同理：" + values.get(2));
        assertTrue(nearHours(values.get(3), before, 720), "9999 小时夹到 720（=30 天）：" + values.get(3));
    }

    @Test
    @DisplayName("按人统计：days 与 sinceHours 同时给就 400，一次都不查库（不静默挑一个）")
    void rejectsBothWindows() {
        assertCode("400", () -> service.operatorStats(null, 7, 6));
        verify(repository, never()).countByOperator(any(), any(), any());
    }

    @Test
    @DisplayName("成功率：边界值不被浮点坑到（全成 / 全败 / 一半）")
    void successRateEdges() {
        assertEquals(1.0d, ReleaseReportService.successRate(4, 0));
        assertEquals(0.0d, ReleaseReportService.successRate(4, 4));
        assertEquals(0.5d, ReleaseReportService.successRate(2, 1));
        assertEquals(0.0d, ReleaseReportService.successRate(0, 0), "没有发布不该算 100%");
    }

    private static void assertCode(String expected, Runnable action) {
        ReleaseReportException e = assertThrows(ReleaseReportException.class, action::run);
        assertEquals(expected, e.code(), e.getMessage());
    }

    private static ReleaseRecordDetail rollback(long id, String application) {
        Instant finishedAt = Instant.parse("2026-12-14T10:02:00Z");
        return new ReleaseRecordDetail(id, application, ReleaseRecord.KIND_ROLLBACK, null, finishedAt, true, null,
                null, 0, 0, "logs/ticket-rollback.md", "registry/athena/order:1.3.0", "41", null, null, null,
                finishedAt, null, null, "{\"kind\":\"rollback\",\"rolledBackTo\":\"registry/athena/order:1.3.0\"}");
    }

    private static ReleaseRecordDetail release(long id, String application) {
        return new ReleaseRecordDetail(id, application, ReleaseRecord.KIND_RELEASE,
                Instant.parse("2026-12-14T09:29:00Z"), Instant.parse("2026-12-14T09:30:12Z"),
                true, "smoke-1", "1001", 11, 0, "logs/ticket.md", "registry/athena/order:1.4.0", "43", null, null,
                null, Instant.parse("2026-12-14T09:30:13Z"), null, null, "{}");
    }

    private static String report(boolean ok, int passed, int failed, String orderId, String requestNo) {
        return """
                {"startedAt":"2026-12-13T11:59:57Z","finishedAt":"2026-12-13T12:00:00Z","requestNo":"%s",
                 "orderId":"%s","assertions":{"passed":%d,"failed":%d},"ok":%s,
                 "targets":{"order":"http://127.0.0.1:8011"},"results":[]}"""
                .formatted(requestNo, orderId, passed, failed, ok);
    }

    private static String report(boolean ok, int passed, int failed, String orderId) {
        return """
                {"startedAt":"2026-12-13T11:59:57Z","finishedAt":"2026-12-13T12:00:00Z","requestNo":"smoke-1",
                 "orderId":"%s","assertions":{"passed":%d,"failed":%d},"ok":%s,
                 "targets":{"order":"http://127.0.0.1:8011"},"results":[]}"""
                .formatted(orderId, passed, failed, ok);
    }

    @Test
    @DisplayName("回滚记录：kind=rollback、没有断言、reportJson 只有 kind 与目标版本")
    void recordsRollback() {
        ReleaseRecord record = service.recordRollback("order-service", " logs/rollback-order-service.md ", " 42 ");

        assertEquals(ReleaseRecord.KIND_ROLLBACK, record.kind());
        assertTrue(record.ok(), "回滚记录恒为 ok：它表示动作已执行，不表示冒烟通过");
        assertEquals(0, record.passed());
        assertEquals(0, record.failed());
        assertNull(record.startedAt(), "回滚没有「开始时间」这回事");
        assertEquals("logs/rollback-order-service.md", record.ticketPath());

        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository).insert(captor.capture());
        ReleaseRecordWrite write = captor.getValue();
        assertEquals(ReleaseRecord.KIND_ROLLBACK, write.kind());
        assertTrue(write.reportJson().contains("\"rolledBackTo\":\"42\""), write.reportJson());
        verify(metrics).record(record);
    }

    @Test
    @DisplayName("回滚落库：被撤那版只查一次，快速回滚与跨度判定共用同一份 source")
    void rollbackHandsSourceToSpanCheck() {
        when(repository.insert(any(ReleaseRecordWrite.class))).thenReturn(77L);
        ReleaseRollbackSource source = new ReleaseRollbackSource(70L, "registry/athena/order:1.4.0", "64",
                Instant.parse("2026-12-20T09:00:00Z"));
        when(repository.findReleaseBefore("order-service", 77L)).thenReturn(Optional.of(source));

        ReleaseRecord record = service.recordRollback("order-service", null, "61");

        verify(repository, times(1)).findReleaseBefore("order-service", 77L);
        verify(metrics).recordFastRollback(record, source.finishedAt());
        verify(metrics).checkRollbackSpan(record, source, "61");
    }

    @Test
    @DisplayName("回滚记录：application 必填且校验，rolledBackTo 超长/含控制字符 400，可空")
    void validatesRollbackInput() {
        assertCode("400", () -> service.recordRollback("", null, null));
        assertCode("400", () -> service.recordRollback("order service", null, null));
        assertCode("400", () -> service.recordRollback("order-service", null, "r".repeat(129)));
        assertCode("400", () -> service.recordRollback("order-service", null, "42\n43"));
        assertCode("400", () -> service.recordRollback("order-service", "p".repeat(513), null));

        ReleaseRecord record = service.recordRollback("order-service", null, "  ");
        assertNull(record.ticketPath());
        verify(repository, times(1)).insert(any(ReleaseRecordWrite.class));
    }

    @Test
    @DisplayName("最近一次带报告原文：值班不用去构建机翻 logs")
    void latestCarriesReportJson() {
        when(repository.findLatestDetail("order-service", null)).thenReturn(Optional.of(
                new ReleaseRecordDetail(9L, "order-service", ReleaseRecord.KIND_RELEASE,
                        Instant.parse("2026-12-13T11:59:57Z"), Instant.parse("2026-12-13T12:00:00Z"),
                        true, "smoke-1", "1001", 11, 0, "logs/ticket.md",
                        "registry/athena/order:1.4.0", "42", null, null, null,
                        Instant.parse("2026-12-13T12:00:01Z"), null, null, report(true, 11, 0, "1001"))));

        ReleaseRecordDetail detail = service.latest("order-service");

        assertEquals("smoke-1", detail.requestNo());
        assertTrue(detail.reportJson().contains("\"assertions\""), "报告原文要整份带回来");
    }

    @Test
    @DisplayName("历史 limit：null/0/负数按默认 10，超上限夹到 50，application 照常校验")
    void historyClampsLimit() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any())).thenReturn(List.of());

        service.history("order-service", null, null, null);
        service.history("order-service", 0, null, null);
        service.history("order-service", -3, null, null);
        service.history("order-service", 999, null, null);

        verify(repository, times(3)).findHistory("order-service", null, null, 10, null, null, null, null, null);
        verify(repository).findHistory("order-service", null, null, 50, null, null, null, null, null);

        assertCode("400", () -> service.history("order service", 5, null, null));
    }

    @Test
    @DisplayName("历史 kind：大小写归一、空白当不传、拼错 400（不许静默当成全部）")
    void historyNormalizesKind() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any())).thenReturn(List.of());

        service.history("order-service", 5, " ROLLBACK ", null);
        verify(repository).findHistory("order-service", ReleaseRecord.KIND_ROLLBACK, null, 5, null, null, null, null, null);

        service.history("order-service", 5, "Release", null);
        verify(repository).findHistory("order-service", ReleaseRecord.KIND_RELEASE, null, 5, null, null, null, null, null);

        service.history("order-service", 5, "  ", null);
        verify(repository, times(1)).findHistory("order-service", null, null, 5, null, null, null, null, null);

        assertCode("400", () -> service.history("order-service", 5, "deploy", null));
        verify(repository, never()).findHistory(any(), eq("deploy"), any(), anyInt(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("写入回执带自增主键：release.sh 拿它直接拼详情地址，不用再猜最近一条")
    void recordReturnsGeneratedId() {
        when(repository.insert(any())).thenReturn(42L);

        ReleaseRecord release = service.record("order-service", null, report(true, 11, 0, "1001"));
        assertEquals(42L, release.id(), "回执里的 id 就是刚写进去那一行");

        when(repository.insert(any())).thenReturn(43L);
        ReleaseRecord rollback = service.recordRollback("order-service", null, "41");
        assertEquals(43L, rollback.id());
    }

    @Test
    @DisplayName("按 id 取单条：报告原文原样带回，不是重新拼的")
    void detailCarriesReportJson() {
        String body = report(false, 9, 2, "1001");
        when(repository.findDetailById(42L)).thenReturn(Optional.of(
                new ReleaseRecordDetail(42L, "order-service", ReleaseRecord.KIND_RELEASE,
                        Instant.parse("2026-12-14T09:29:00Z"), Instant.parse("2026-12-14T09:30:12Z"),
                        false, "smoke-1", "1001", 9, 2, "logs/ticket.md",
                        "registry/athena/order:1.4.0", "43", null, null, null,
                        Instant.parse("2026-12-14T09:30:13Z"), null, null, body)));

        ReleaseRecordDetail detail = service.detail(42L);

        assertEquals(42L, detail.id());
        assertEquals(body, detail.reportJson());
        assertEquals("43", detail.revision());
        verify(repository, times(1)).findDetailById(42L);
    }

    @Test
    @DisplayName("详情带「被哪张回滚单滚掉了」：发布记录后面有回滚就指向它")
    void detailCarriesRollbackRef() {
        when(repository.findDetailById(42L)).thenReturn(Optional.of(release(42L, "order-service")));
        Instant rolledBackAt = Instant.parse("2026-12-14T10:02:00Z");
        when(repository.findRollbackAfter("order-service", 42L))
                .thenReturn(Optional.of(new ReleaseRollbackRef(99L, rolledBackAt, "registry/athena/order:1.3.0")));

        ReleaseRecordDetail detail = service.detail(42L);

        assertNotNull(detail.rolledBackBy(), "有回滚单就要给出来");
        assertEquals(99L, detail.rolledBackBy().id());
        assertEquals(rolledBackAt, detail.rolledBackBy().finishedAt());
        assertEquals("registry/athena/order:1.3.0", detail.rolledBackBy().rolledBackTo());
        verify(repository, times(1)).findRollbackAfter("order-service", 42L);
        verify(repository, never()).findReleaseBefore(any(), anyLong());
        assertNull(detail.rolledBackFrom(), "发布记录不会「被撤」，那是回滚单上的字段");
    }

    @Test
    @DisplayName("回滚记录自己不查「被回滚」：多查一次只是白跑")
    void rollbackRecordHasNoRollbackRef() {
        when(repository.findDetailById(99L)).thenReturn(Optional.of(
                new ReleaseRecordDetail(99L, "order-service", ReleaseRecord.KIND_ROLLBACK, null,
                        Instant.parse("2026-12-14T10:02:00Z"), true, null, null, 0, 0, null, null, null, null, null,
                        null, Instant.parse("2026-12-14T10:02:00Z"), null, null, "{\"kind\":\"rollback\"}")));

        ReleaseRecordDetail detail = service.detail(99L);

        assertNull(detail.rolledBackBy());
        verify(repository, never()).findRollbackAfter(any(), anyLong());
        verify(repository, times(1)).findReleaseBefore("order-service", 99L);
    }

    @Test
    @DisplayName("回滚详情带「撤的是哪一版」：镜像与 revision 直接可读，不用再翻 history")
    void rollbackDetailCarriesSource() {
        when(repository.findDetailById(99L)).thenReturn(Optional.of(rollback(99L, "order-service")));
        Instant releasedAt = Instant.parse("2026-12-14T09:30:12Z");
        when(repository.findReleaseBefore("order-service", 99L)).thenReturn(Optional.of(
                new ReleaseRollbackSource(42L, "registry/athena/order:1.4.0", "43", releasedAt)));

        ReleaseRecordDetail detail = service.detail(99L);

        assertNotNull(detail.rolledBackFrom(), "回滚单要说清楚撤的是哪一版");
        assertEquals(42L, detail.rolledBackFrom().id());
        assertEquals("registry/athena/order:1.4.0", detail.rolledBackFrom().imageTag());
        assertEquals("43", detail.rolledBackFrom().revision());
        assertEquals(releasedAt, detail.rolledBackFrom().finishedAt());
        assertNull(detail.rolledBackBy(), "回滚单不会「被回滚」");
    }

    @Test
    @DisplayName("之前一版都没发过时 rolledBackFrom 是 null，不报错")
    void rollbackDetailWithoutSource() {
        when(repository.findDetailById(99L)).thenReturn(Optional.of(rollback(99L, "order-service")));
        when(repository.findReleaseBefore("order-service", 99L)).thenReturn(Optional.empty());

        ReleaseRecordDetail detail = service.detail(99L);

        assertNull(detail.rolledBackFrom());
        assertEquals(99L, detail.id(), "其余字段照旧");
    }

    @Test
    @DisplayName("没有回滚单就是 null，不报错——「没被回滚」和「查不到回滚」不用分")
    void detailWithoutRollbackRef() {
        when(repository.findDetailById(42L)).thenReturn(Optional.of(release(42L, "order-service")));
        when(repository.findRollbackAfter("order-service", 42L)).thenReturn(Optional.empty());

        ReleaseRecordDetail detail = service.detail(42L);

        assertNull(detail.rolledBackBy());
        assertEquals(42L, detail.id(), "其余字段照旧");
    }

    @Test
    @DisplayName("latest 也带这个字段；回滚单没写 rolledBackTo 时仍给 id，只是版本未知")
    void latestCarriesRollbackRefWithoutTarget() {
        when(repository.findLatestDetail("order-service", null)).thenReturn(Optional.of(release(9L, "order-service")));
        when(repository.findRollbackAfter("order-service", 9L))
                .thenReturn(Optional.of(new ReleaseRollbackRef(99L, Instant.parse("2026-12-14T10:02:00Z"), null)));

        ReleaseRecordDetail detail = service.latest("order-service");

        assertNotNull(detail.rolledBackBy());
        assertEquals(99L, detail.rolledBackBy().id());
        assertNull(detail.rolledBackBy().rolledBackTo(), "「被回滚过」与「滚回哪个版本不知道」是两件事");
    }

    @Test
    @DisplayName("按 id 取单条：缺 id / 非正数 400（不碰仓储），查不到 404")
    void detailRejectsBadId() {
        assertCode("400", () -> service.detail(null));
        assertCode("400", () -> service.detail(0L));
        assertCode("400", () -> service.detail(-1L));
        verify(repository, never()).findDetailById(anyLong());

        when(repository.findDetailById(999L)).thenReturn(Optional.empty());
        assertCode("404", () -> service.detail(999L));
    }

    @Test
    @DisplayName("报告里的 requestNo / orderId 也卡列宽：超长与换行 400，不往库里塞")
    void rejectsOversizedRequestNoAndOrderId() {
        assertCode("400", () -> service.record("order-service", null, report(true, 1, 0,
                "1", "r".repeat(ReleaseReportService.MAX_REQUEST_NO_LENGTH + 1))));
        assertCode("400", () -> service.record("order-service", null, report(true, 1, 0,
                "1", "smoke\n1")));
        assertCode("400", () -> service.record("order-service", null, report(true, 1, 0,
                "o".repeat(ReleaseReportService.MAX_ORDER_ID_LENGTH + 1), "smoke-1")));
        // 换个中间夹换行的：末尾换行会被 trim 掉，那是正常的「脚本多打了个回车」，不算脏数据
        assertCode("400", () -> service.record("order-service", null, report(true, 1, 0, "10\n01", "smoke-1")));
        verify(repository, never()).insert(any());
    }

    @Test
    @DisplayName("刚好到列宽的两个字段照样能落库，值仍是去空白后的原文")
    void acceptsFieldsAtColumnWidth() {
        String requestNo = "r".repeat(ReleaseReportService.MAX_REQUEST_NO_LENGTH);
        String orderId = "o".repeat(ReleaseReportService.MAX_ORDER_ID_LENGTH);
        service.record("order-service", null, report(true, 1, 0, orderId, requestNo));

        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository).insert(captor.capture());
        assertEquals(requestNo, captor.getValue().requestNo(), "128 正好放得下 VARCHAR(128)");
        assertEquals(orderId, captor.getValue().orderId(), "64 正好放得下 VARCHAR(64)");
    }

    @Test
    @DisplayName("按 requestNo 取单条：值班手上只有冒烟输出的请求号，不用先翻 history")
    void detailByRequestNo() {
        String body = report(false, 9, 2, "1001");
        when(repository.findDetailByRequestNo("smoke-1")).thenReturn(Optional.of(
                new ReleaseRecordDetail(42L, "order-service", ReleaseRecord.KIND_RELEASE,
                        Instant.parse("2026-12-14T09:29:00Z"), Instant.parse("2026-12-14T09:30:12Z"),
                        false, "smoke-1", "1001", 9, 2, null, null, null, null, null, null,
                        Instant.parse("2026-12-14T09:30:13Z"), null, null, body)));

        ReleaseRecordDetail detail = service.detail(null, "  smoke-1  ");

        assertEquals(42L, detail.id());
        assertEquals(body, detail.reportJson());
        assertEquals("smoke-1", detail.requestNo(), "两边空白要去掉再查");
        verify(repository, times(1)).findDetailByRequestNo("smoke-1");
        verify(repository, never()).findDetailById(anyLong());
    }

    @Test
    @DisplayName("id 与 requestNo 二选一：同时给 / 都不给 / 只给空白都 400，且不碰仓储")
    void detailRejectsAmbiguousCoordinates() {
        assertCode("400", () -> service.detail(42L, "smoke-1"));
        assertCode("400", () -> service.detail(null, null));
        assertCode("400", () -> service.detail(null, "   "));
        verify(repository, never()).findDetailById(anyLong());
        verify(repository, never()).findDetailByRequestNo(any());

        assertCode("400", () -> service.detail(null, "r".repeat(ReleaseReportService.MAX_REQUEST_NO_LENGTH + 1)));
        assertCode("400", () -> service.detail(null, "smoke\n1"));
        verify(repository, never()).findDetailByRequestNo(any());

        when(repository.findDetailByRequestNo("no-such")).thenReturn(Optional.empty());
        assertCode("404", () -> service.detail(null, "no-such"));
    }

    @Test
    @DisplayName("历史每行带 id：拿它才能再去取原文")
    void historyRowsCarryId() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any())).thenReturn(List.of(
                new ReleaseHistoryItem(42L, "order-service", ReleaseRecord.KIND_RELEASE,
                        Instant.parse("2026-12-14T09:30:12Z"), false, "smoke-1", "1001", 9, 2,
                        "logs/ticket.md", "registry/athena/order:1.4.0", "43", null, null, null,
                        Instant.parse("2026-12-14T09:30:13Z"), null)));

        List<ReleaseHistoryItem> rows = service.history("order-service", 10, null, null, null);

        assertEquals(1, rows.size());
        assertEquals(42L, rows.get(0).id());
    }

    @Test
    @DisplayName("历史时间窗：非正数不限，N 小时按 N 小时算，超上限夹到 30 天")
    void historyClampsWindow() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any())).thenReturn(List.of());

        service.history("order-service", 5, null, 0);
        service.history("order-service", 5, null, -2);
        verify(repository, times(2)).findHistory("order-service", null, null, 5, null, null, null, null, null);

        ArgumentCaptor<Instant> captor = ArgumentCaptor.forClass(Instant.class);
        clearInvocations(repository);
        service.history("order-service", 5, null, 48);
        service.history("order-service", 5, null, ReleaseReportService.MAX_HISTORY_SINCE_HOURS * 10);
        verify(repository, times(2)).findHistory(eq("order-service"), isNull(), captor.capture(), eq(5), isNull(), isNull(), isNull(), isNull(), isNull());

        Instant now = Instant.now();
        Instant twoDays = captor.getAllValues().get(0);
        Instant capped = captor.getAllValues().get(1);
        assertTrue(!twoDays.isAfter(now.minus(Duration.ofHours(48)).plusSeconds(5)), "48 小时窗：" + twoDays);
        assertTrue(!twoDays.isBefore(now.minus(Duration.ofHours(48)).minusSeconds(60)), "48 小时窗：" + twoDays);
        assertTrue(!capped.isAfter(now.minus(Duration.ofHours(ReleaseReportService.MAX_HISTORY_SINCE_HOURS))
                .plusSeconds(5)), "超上限要夹到 30 天：" + capped);
    }

    @Test
    @DisplayName("历史按镜像筛：精确透传（大小写与 @sha256: 不折叠），空白当不传，控制符/超长 400")
    void historyFiltersByImage() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any())).thenReturn(List.of());
        String image = "registry/athena/order:1.4.0@sha256:" + "a".repeat(64);

        service.history("order-service", 5, null, null, image);
        verify(repository).findHistory("order-service", null, null, 5, image, null, null, null, null);

        service.history("order-service", 5, null, null, "   ");
        verify(repository).findHistory("order-service", null, null, 5, null, null, null, null, null);

        assertCode("400", () -> service.history("order-service", 5, null, null, "repo/order:1.4\n0"));
        assertCode("400", () -> service.history("order-service", 5, null, null,
                "x".repeat(ReleaseReportService.MAX_IMAGE_LENGTH + 1)));
        verify(repository, never()).findHistory(any(), any(), any(), anyInt(), any(), eq("repo/order:1.4\n0"), any(), any(), any());
    }

    @Test
    @DisplayName("历史按人筛：前后空白 trim、空白当不传、控制符与超长 400，能和镜像一起用")
    void historyFiltersByOperator() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any())).thenReturn(List.of());

        service.history("order-service", 5, null, null, null, "  zhang.san  ");
        service.history("order-service", 5, null, null, null, "zhang.san");
        verify(repository, times(2)).findHistory("order-service", null, null, 5, null, "zhang.san", null, null, null);

        service.history("order-service", 5, null, null, null, "   ");
        verify(repository).findHistory("order-service", null, null, 5, null, null, null, null, null);

        // 和镜像一起用：两个条件都要透传，不能只剩一个
        service.history("order-service", 5, null, null, "registry/athena/order:1.4.0", "zhang.san");
        verify(repository).findHistory("order-service", null, null, 5,
                "registry/athena/order:1.4.0", "zhang.san", null, null, null);

        assertCode("400", () -> service.history("order-service", 5, null, null, null, "zhang\nsan"));
        assertCode("400", () -> service.history("order-service", 5, null, null, null,
                "x".repeat(ReleaseReportService.MAX_OPERATOR_LENGTH + 1)));
        verify(repository, never()).findHistory(any(), any(), any(), anyInt(), any(), eq("zhang\nsan"), any(), any(), any());
    }

    @Test
    @DisplayName("历史按批筛：trim 后透传、空白当不传，能和 kind 一起用")
    void historyFiltersByBatch() {
        when(repository.findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(), any()))
                .thenReturn(List.of());

        service.history("order-service", 10, null, null, null, null, null, null, "  CHG-20261222-01  ");
        service.history("order-service", 10, null, null, null, null, null, null, "CHG-20261222-01");
        verify(repository, times(2)).findHistory("order-service", null, null, 10, null, null, null, null,
                "CHG-20261222-01");

        // 只给一堆空白：等于没给批次，不能把 batch_no = '   ' 拼进 SQL
        service.history("order-service", 10, null, null, null, null, null, null, "   ");
        verify(repository).findHistory("order-service", null, null, 10, null, null, null, null, null);

        // 和 kind 一起用：两个条件都要透传
        service.history("order-service", 10, "release", null, null, null, null, null, "CHG-20261222-01");
        verify(repository).findHistory("order-service", ReleaseRecord.KIND_RELEASE, null, 10, null, null, null,
                null, "CHG-20261222-01");
    }

    @Test
    @DisplayName("历史按批筛：批次号控制符与超长 400（判据与上报口同一份）")
    void historyRejectsBadBatchNo() {
        assertCode("400", () -> service.history("order-service", 10, null, null, null, null, null, null,
                "CHG\n1"));
        assertCode("400", () -> service.history("order-service", 10, null, null, null, null, null, null,
                "x".repeat(ReleaseReportService.MAX_BATCH_NO_LENGTH + 1)));
        verify(repository, never()).findHistory(any(), any(), any(), anyInt(), any(), any(), any(), any(),
                eq("CHG\n1"));
    }

    @Test
    @DisplayName("批次：上报带上就落库（前后空白去掉），不给就留空；回滚记录永不带批次")
    void recordsBatchNo() {
        service.record("order-service", null, null, null, null, null, null, " CHG-20261222-01 ",
                report(true, 1, 0, "1"));
        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository).insert(captor.capture());
        assertEquals("CHG-20261222-01", captor.getValue().batchNo());

        clearInvocations(repository);
        service.record("order-service", null, report(true, 1, 0, "1"));
        verify(repository).insert(captor.capture());
        assertNull(captor.getValue().batchNo(), "没给批次就落 NULL，与加这列之前一样");

        clearInvocations(repository);
        service.recordRollback("order-service", null, "41");
        verify(repository).insert(captor.capture());
        assertNull(captor.getValue().batchNo(), "回滚不属于任何一批");
    }

    @Test
    @DisplayName("批次号：控制符与超长 400，空白当没给（空变量拼进 URL 是常事）")
    void rejectsBadBatchNo() {
        assertCode("400", () -> service.record("order-service", null, null, null, null, null, null, "CHG\n1",
                report(true, 1, 0, "1")));
        assertCode("400", () -> service.record("order-service", null, null, null, null, null, null,
                "x".repeat(ReleaseReportService.MAX_BATCH_NO_LENGTH + 1), report(true, 1, 0, "1")));
        verify(repository, never()).insert(any());

        // 空白与空串都当没给：不 400、落 NULL
        service.record("order-service", null, null, null, null, null, null, "   ", report(true, 1, 0, "1"));
        ArgumentCaptor<ReleaseRecordWrite> captor = ArgumentCaptor.forClass(ReleaseRecordWrite.class);
        verify(repository).insert(captor.capture());
        assertNull(captor.getValue().batchNo());
    }

    @Test
    @DisplayName("按批看：给了清单才说得出谁没发；每服务取最近一条（id 大的）")
    void batchCountsMissing() {
        when(repository.findBatch("CHG-1", "athena-prod")).thenReturn(List.of(
                new ReleaseBatchRow(9, "order-service", true, "registry/athena/order:1.4.0", "42",
                        Instant.parse("2026-12-22T10:12:03Z"), "zhang.san"),
                new ReleaseBatchRow(8, "order-service", false, "registry/athena/order:1.4.0", "41",
                        Instant.parse("2026-12-22T09:00:00Z"), "zhang.san"),
                new ReleaseBatchRow(7, "stock-service", true, "registry/athena/stock:1.4.0", "7",
                        Instant.parse("2026-12-22T10:20:41Z"), null)));

        ReleaseBatchView view = service.batch("CHG-1",
                " order-service , stock-service , point-service , order-service ", "athena-prod");

        assertEquals("CHG-1", view.batchNo());
        assertEquals(3, view.expected(), "清单去重后是 3 个");
        assertEquals(2, view.reported());
        assertEquals(0, view.failed());
        assertEquals(List.of("point-service"), view.missing());
        assertEquals(List.of("order-service", "stock-service", "point-service"),
                view.applications().stream().map(ReleaseBatchItem::application).toList(), "顺序按清单");
        assertEquals("ok", view.applications().get(0).state());
        assertEquals("42", view.applications().get(0).revision(), "取最近那条，不是更早失败那条");
        assertEquals("missing", view.applications().get(2).state());
        assertNull(view.applications().get(2).image(), "没发过就不编镜像");
        assertNull(view.applications().get(2).finishedAt());
        assertEquals(2, view.applications().get(0).attempts(), "同批发两次要看得出来（42 与 41 两条）");
        assertEquals(1, view.applications().get(1).attempts());
        assertEquals(0, view.applications().get(2).attempts(), "没发过的次数是 0，不是 1");
    }

    @Test
    @DisplayName("按批看：attempts 数的是这批里的记录条数（重发三次就是 3），只算这个环境的")
    void batchCountsAttempts() {
        when(repository.findBatch("CHG-2", "athena-prod")).thenReturn(List.of(
                new ReleaseBatchRow(12, "order-service", true, "registry/athena/order:1.4.2", "44",
                        Instant.parse("2026-12-22T11:00:00Z"), "zhang.san"),
                new ReleaseBatchRow(11, "order-service", false, "registry/athena/order:1.4.2", "44",
                        Instant.parse("2026-12-22T10:40:00Z"), "zhang.san"),
                new ReleaseBatchRow(10, "order-service", false, "registry/athena/order:1.4.2", "44",
                        Instant.parse("2026-12-22T10:20:00Z"), "zhang.san"),
                new ReleaseBatchRow(9, "stock-service", true, "registry/athena/stock:2.0.1", "7",
                        Instant.parse("2026-12-22T10:50:00Z"), null)));

        ReleaseBatchView view = service.batch("CHG-2", "order-service,stock-service", "athena-prod");

        assertEquals(3, view.applications().get(0).attempts(), "改了三次才过，次数要留着");
        assertEquals(1, view.applications().get(1).attempts());
        assertEquals(2, view.reported(), "reported 是「几个服务发了」的个数（order、stock），不是记录条数 3");
        assertEquals(0, view.failed(), "最后一个 ok，就算 ok");
        verify(repository).findBatch("CHG-2", "athena-prod");
    }

    @Test
    @DisplayName("按批看：不给清单只报上报过的，expected/missing 留空——不假装这批只有他们")
    void batchWithoutApplicationList() {
        when(repository.findBatch("CHG-1", null)).thenReturn(List.of(
                new ReleaseBatchRow(7, "stock-service", false, "registry/athena/stock:1.3.0", "6",
                        Instant.parse("2026-12-22T10:20:41Z"), null)));

        ReleaseBatchView view = service.batch("CHG-1", "   ", null);

        assertNull(view.expected(), "不知道本该有谁，就不能说「应有 1 个」");
        assertNull(view.missing());
        assertEquals(1, view.reported());
        assertEquals(1, view.failed());
        assertEquals("failed", view.applications().get(0).state());
        verify(repository).findBatch("CHG-1", null);
    }

    @Test
    @DisplayName("按批看：缺 batchNo / 空清单 / 超 20 个 / 非法服务名 / 超长批次号都是 400，一次库都不查")
    void batchRejectsBadInput() {
        assertCode("400", () -> service.batch(null, null, null));
        assertCode("400", () -> service.batch("   ", null, null));
        assertCode("400", () -> service.batch("CHG-1", " , , ", null));
        assertCode("400", () -> service.batch("CHG-1", "order service", null));
        assertCode("400", () -> service.batch("CHG-1",
                java.util.stream.IntStream.rangeClosed(1, ReleaseReportService.MAX_BATCH_APPLICATIONS + 1)
                        .mapToObj(i -> "app" + i).collect(java.util.stream.Collectors.joining(",")), null));
        assertCode("400", () -> service.batch("x".repeat(ReleaseReportService.MAX_BATCH_NO_LENGTH + 1), null, null));
        verify(repository, never()).findBatch(any(), any());
    }
}
