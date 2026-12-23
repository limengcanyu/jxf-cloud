package com.spring.cloud.alert.service.receipt;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 回执逻辑的单元测试：脏数据跳过、恢复状态映射、确认的两类错误、limit 收口。
 * 真实 SQL 由 {@link AlertReceiptIntegrationTest} 用 MySQL 跑。
 */
class AlertReceiptServiceTest {

    private AlertReceiptRepository repository;

    private AlertReceiptMetrics metrics;

    private AlertWebhookNotifier notifier;

    private AlertReceiptService service;

    @BeforeEach
    void setUp() {
        repository = mock(AlertReceiptRepository.class);
        metrics = mock(AlertReceiptMetrics.class);
        notifier = mock(AlertWebhookNotifier.class);
        service = new AlertReceiptService(repository, metrics, notifier);
    }

    @Test
    @DisplayName("缺 fingerprint 的告警跳过，不写库")
    void skipsAlertWithoutFingerprint() {
        AlertReceiptService.Receipt receipt = service.receive(payload(alert("firing", null, "AthenaX", null)));

        assertEquals(0, receipt.recorded());
        assertEquals(1, receipt.skipped());
        verify(metrics).event("skipped");
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("缺 alertname 的告警同样跳过")
    void skipsAlertWithoutAlertName() {
        AlertReceiptService.Receipt receipt = service.receive(payload(alert("firing", "fp-1", null, null)));

        assertEquals(0, receipt.recorded());
        assertEquals(1, receipt.skipped());
        verify(repository, never()).upsertEvent(any());
    }

    @Test
    @DisplayName("resolved 映射成 RESOLVED 并带 endsAt")
    void mapsResolvedStatus() {
        Instant startsAt = Instant.parse("2026-12-13T08:00:00Z");
        Instant endsAt = Instant.parse("2026-12-13T08:05:00Z");
        AlertmanagerPayload.Alert alert = new AlertmanagerPayload.Alert("resolved",
                Map.of("alertname", "AthenaOutboxDeadLetters", "severity", "warning", "application", "order-service"),
                Map.of("summary", "死信", "runbook_url", "https://example.com/runbook.md#alert-x"),
                startsAt, endsAt, "fp-2");

        service.receive(payload(alert));

        ArgumentCaptor<AlertEventWrite> captor = ArgumentCaptor.forClass(AlertEventWrite.class);
        verify(repository).upsertEvent(captor.capture());
        AlertEventWrite write = captor.getValue();
        assertEquals("RESOLVED", write.status());
        assertEquals(endsAt, write.endsAt());
        assertEquals(startsAt, write.startsAt());
        assertEquals("order-service", write.application());
        assertEquals("https://example.com/runbook.md#alert-x", write.runbookUrl());
        verify(metrics).event("resolved");
    }

    @Test
    @DisplayName("写库失败时先记 failed 再抛出，让 Alertmanager 重投")
    void rethrowsWhenWriteFails() {
        doThrow(new IllegalStateException("db down")).when(repository).upsertEvent(any());

        assertThrows(IllegalStateException.class,
                () -> service.receive(payload(alert("firing", "fp-3", "AthenaX", null))));
        verify(metrics).event("failed");
    }

    @Test
    @DisplayName("确认缺 by 直接 400")
    void ackWithoutByIsBadRequest() {
        AlertReceiptException error = assertThrows(AlertReceiptException.class,
                () -> service.ack(new AckRequest("fp-1", " ", null)));

        assertEquals("400", error.code());
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("确认一个没有 FIRING 事件的告警返回 404")
    void ackUnknownFingerprintIsNotFound() {
        when(repository.findLatestFiring("fp-missing")).thenReturn(Optional.empty());

        AlertReceiptException error = assertThrows(AlertReceiptException.class,
                () -> service.ack(new AckRequest("fp-missing", "rock", null)));

        assertEquals("404", error.code());
    }

    @Test
    @DisplayName("确认的是最近一轮的 startsAt，不是随便哪一轮")
    void ackRecordsLatestRound() {
        Instant startsAt = Instant.parse("2026-12-13T09:00:00Z");
        AlertEvent event = new AlertEvent(1L, "fp-9", "AthenaX", "warning", "order-service", "FIRING",
                "摘要", "https://example.com/#alert-x", "group-1", startsAt, null, startsAt, null, null);
        when(repository.findLatestFiring("fp-9")).thenReturn(Optional.of(event));

        AlertReceiptService.AckResult result = service.ack(new AckRequest("fp-9", " rock ", " 处理中 "));

        verify(repository).upsertAck(eq("fp-9"), eq("AthenaX"), eq("rock"), eq("处理中"), any(), eq(startsAt));
        assertEquals(startsAt, result.startsAt());
        assertEquals("rock", result.ackBy());
        verify(metrics).ack();
    }

    @Test
    @DisplayName("limit 收口：大于 200 按 200 查，缺省按 50 查")
    void clampsLimit() {
        service.pending(500);
        verify(repository).findPending(200);

        service.pending(null);
        verify(repository).findPending(50);
    }

    @Test
    @DisplayName("since 不是 ISO-8601 时返回 400，不去查库")
    void rejectsBrokenSince() {
        AlertReceiptException error = assertThrows(AlertReceiptException.class,
                () -> service.events("2026-12-13", 10));

        assertEquals("400", error.code());
        verify(repository, never()).findEvents(any(), anyInt());
    }

    @Test
    @DisplayName("空 webhook 直接返回 0，不碰数据库")
    void ignoresEmptyPayload() {
        assertTrue(service.receive(null).recorded() == 0);
        assertTrue(service.receive(new AlertmanagerPayload("4", "firing", "g", List.of())).recorded() == 0);
        verifyNoInteractions(repository);
    }

    private static AlertmanagerPayload payload(AlertmanagerPayload.Alert alert) {
        return new AlertmanagerPayload("4", "firing", "group-1", List.of(alert));
    }

    private static AlertmanagerPayload.Alert alert(String status, String fingerprint, String alertName,
                                                   String application) {
        Map<String, String> labels = new java.util.HashMap<>();
        labels.put("severity", "warning");
        if (alertName != null) {
            labels.put("alertname", alertName);
        }
        if (application != null) {
            labels.put("application", application);
        }
        return new AlertmanagerPayload.Alert(status, labels, Map.of("summary", "s"),
                Instant.parse("2026-12-13T08:00:00Z"), null, fingerprint);
    }
}
