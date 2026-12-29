package com.spring.cloud.alert.service.receipt;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 重投一轮的行为：发成功删行、失败排下一次、到上限转死信、撞锁跳过、整轮抛异常不打死。
 *
 * <p>仓储与 notifier 都是 mock：这里要钉的是「一轮下来调了哪些方法、传了什么」，
 * 真库与真 HTTP 由 {@link AlertNotifyRetryIntegrationTest} 负责。</p>
 */
class AlertNotifyRetrySchedulerTest {

    private AlertNotifyRetryRepository repository;

    private AlertWebhookNotifier notifier;

    private AlertReceiptMetrics metrics;

    private SimpleMeterRegistry registry;

    private AlertNotifyProperties.Retry config;

    private AlertNotifyRetryService service;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        repository = mock(AlertNotifyRetryRepository.class);
        notifier = mock(AlertWebhookNotifier.class);
        metrics = new AlertReceiptMetrics(registry, mock(AlertReceiptRepository.class));
        config = retryConfig();
        service = new AlertNotifyRetryService(repository, notifier, metrics, config, registry);
    }

    @Test
    @DisplayName("发成功：删行、计 sent")
    void deletesRowOnSuccess() {
        when(repository.claimDue(any(), any(), anyInt())).thenReturn(List.of(record(7, 1)));
        when(notifier.send("payload", 1)).thenReturn(AlertWebhookNotifier.SendResult.ok());

        AlertNotifyRetryService.RunResult result = service.runOnce();

        assertFalse(result.skipped());
        assertEquals(1, result.sent());
        verify(repository).deleteSent(7);
        verify(repository, never()).markRetry(anyLong(), anyInt(), any(), any(), any());
        assertEquals(1.0, retryCount("sent"));
    }

    @Test
    @DisplayName("失败了：attempts+1、下次时间在将来、原因入库")
    void schedulesNextAttemptOnFailure() {
        when(repository.claimDue(any(), any(), anyInt())).thenReturn(List.of(record(8, 1)));
        when(notifier.send("payload", 1)).thenReturn(AlertWebhookNotifier.SendResult.failed("HTTP 500"));

        AlertNotifyRetryService.RunResult result = service.runOnce();

        assertEquals(1, result.failed());
        org.mockito.ArgumentCaptor<Instant> next = org.mockito.ArgumentCaptor.forClass(Instant.class);
        org.mockito.ArgumentCaptor<Instant> now = org.mockito.ArgumentCaptor.forClass(Instant.class);
        verify(repository).markRetry(eq(8L), eq(2), next.capture(), eq("HTTP 500"), now.capture());
        assertTrue(next.getValue().isAfter(now.getValue()), "第二次重投要排到将来（20 秒后）");
        assertEquals(1.0, retryCount("failed"));
    }

    @Test
    @DisplayName("到上限：转死信、计 exhausted")
    void marksDeadAtLimit() {
        when(repository.claimDue(any(), any(), anyInt())).thenReturn(List.of(record(9, 4)));
        when(notifier.send("payload", 4)).thenReturn(AlertWebhookNotifier.SendResult.failed("HTTP 500"));

        AlertNotifyRetryService.RunResult result = service.runOnce();

        assertEquals(1, result.dead());
        verify(repository).markDead(eq(9L), eq(5), eq("HTTP 500"), any());
        verify(repository, never()).markRetry(anyLong(), anyInt(), any(), any(), any());
        assertEquals(1.0, retryCount("exhausted"));
    }

    @Test
    @DisplayName("边界是 >=：第 4 次失败就该收，不能多试一次")
    void stopsExactlyAtMaxAttempts() {
        when(repository.claimDue(any(), any(), anyInt())).thenReturn(List.of(record(10, 3)));
        when(notifier.send("payload", 3)).thenReturn(AlertWebhookNotifier.SendResult.failed("HTTP 500"));

        AlertNotifyRetryService.RunResult result = service.runOnce();

        assertEquals(1, result.dead(), "attempts 3 + 1 = 4，等于 maxAttempts(4) 就该转死信");
        verify(repository, never()).markRetry(anyLong(), anyInt(), any(), any(), any());
    }

    @Test
    @DisplayName("已有一轮在跑：跳过，不查库")
    void skipsWhenLocked() throws InterruptedException {
        // ReentrantLock 是可重入的，同一线程 lock 之后 tryLock 仍会成功——必须换个线程占着锁。
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            service.roundLock.lock();
            locked.countDown();
            try {
                release.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                service.roundLock.unlock();
            }
        }, "retry-round-holder");
        holder.start();
        try {
            assertTrue(locked.await(5, java.util.concurrent.TimeUnit.SECONDS), "holder 线程没在 5 秒内拿到锁");

            AlertNotifyRetryService.RunResult result = service.runOnce();

            assertTrue(result.skipped());
            verify(repository, never()).claimDue(any(), any(), anyInt());
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }

    @Test
    @DisplayName("整轮抛异常：不打死，结果照常返回")
    void survivesRoundFailure() {
        when(repository.claimDue(any(), any(), anyInt())).thenThrow(new IllegalStateException("表不存在"));

        AlertNotifyRetryService.RunResult result = service.runOnce();

        assertFalse(result.skipped());
        assertEquals(0, result.sent());
        assertEquals(1.0, retryCount("failed"));
        assertFalse(service.inFlight(), "finally 里要放锁，否则一轮失败后任务再也跑不起来");
    }

    @Test
    @DisplayName("retry.enabled=false：一轮什么都不做")
    void doesNothingWhenDisabled() {
        config.setEnabled(false);

        AlertNotifyRetryService.RunResult result = service.runOnce();

        assertTrue(result.skipped());
        verify(repository, never()).claimDue(any(), any(), anyInt());
    }

    @Test
    @DisplayName("列表只认 pending / dead")
    void rejectsUnknownStatusFilter() {
        when(repository.find("PENDING", 50)).thenReturn(List.of(record(11, 1)));

        assertEquals(1, service.list(null, null).size());
        AlertReceiptException error = org.junit.jupiter.api.Assertions.assertThrows(AlertReceiptException.class,
                () -> service.list("sent", 10));
        assertEquals("400", error.code());
    }

    @Test
    @DisplayName("summary 的计数来自一条 GROUP BY")
    void countsFromRepository() {
        when(repository.countByStatus()).thenReturn(Map.of(
                AlertNotifyRetryRecord.PENDING, 3, AlertNotifyRetryRecord.DEAD, 2));

        assertEquals(3, service.counts().get(AlertNotifyRetryRecord.PENDING));
        assertEquals(2, service.counts().get(AlertNotifyRetryRecord.DEAD));
    }

    @Test
    @DisplayName("dead / pending 两个 Gauge 读的就是库里的状态计数")
    void gaugesReadCounts() {
        when(repository.countByStatus()).thenReturn(Map.of(AlertNotifyRetryRecord.PENDING, 2,
                AlertNotifyRetryRecord.DEAD, 3));

        assertEquals(3.0, registry.get("athena.alert.notify.retry.dead").gauge().value());
        assertEquals(2.0, registry.get("athena.alert.notify.retry.pending").gauge().value());
    }

    @Test
    @DisplayName("查库失败给 NaN 不给 0：0 会被规则读成「没有死信」")
    void gaugesAreNaNWhenQueryFails() {
        when(repository.countByStatus()).thenThrow(new IllegalStateException("Communications link failure"));

        assertTrue(Double.isNaN(registry.get("athena.alert.notify.retry.dead").gauge().value()));
        assertTrue(Double.isNaN(registry.get("athena.alert.notify.retry.pending").gauge().value()));
    }

    private double retryCount(String result) {
        io.micrometer.core.instrument.Counter counter = registry.find("athena.alert.notify.retry")
                .tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static AlertNotifyRetryRecord record(long id, int attempts) {
        Instant now = Instant.now();
        return new AlertNotifyRetryRecord(id, "webhook", "fp-" + id, "AthenaX", "firing",
                now.minusSeconds(60), "payload", AlertNotifyRetryRecord.PENDING, attempts,
                now.minusSeconds(1), "HTTP 500", now.minusSeconds(120), now.minusSeconds(1));
    }

    static AlertNotifyProperties.Retry retryConfig() {
        AlertNotifyProperties.Retry config = new AlertNotifyProperties.Retry();
        config.setMaxAttempts(4);
        config.setInitialDelay(Duration.ofSeconds(10));
        config.setMultiplier(2);
        config.setMaxDelay(Duration.ofMinutes(5));
        config.setInterval(Duration.ofSeconds(15));
        config.setBatchSize(20);
        config.setClaimLease(Duration.ofSeconds(60));
        return config;
    }
}
