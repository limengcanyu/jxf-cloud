package com.spring.cloud.alert.service.receipt;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 死信清理一轮的行为：关掉不做、撞锁跳过、整轮失败不打死且下一轮照排。
 *
 * <p>清理本身走真库（{@link AlertNotifyRetryArchiverIntegrationTest}），这里只钉调度外壳。</p>
 */
class AlertNotifyRetryArchiveSchedulerTest {

    private static final Duration RETENTION = Duration.ofDays(30);

    private static final Duration INTERVAL = Duration.ofHours(1);

    private AlertNotifyRetryArchiver archiver;

    private AlertReceiptMetrics metrics;

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        archiver = mock(AlertNotifyRetryArchiver.class);
        metrics = new AlertReceiptMetrics(registry, mock(AlertReceiptRepository.class));
    }

    @Test
    @DisplayName("关掉清理：一轮什么都不做，也不碰库")
    void skipsWhenDisabled() {
        AlertNotifyRetryArchiveScheduler scheduler = new AlertNotifyRetryArchiveScheduler(archiver, metrics,
                RETENTION, INTERVAL, false);

        AlertNotifyRetryArchiveScheduler.RunResult result = scheduler.runOnce();

        assertTrue(result.skipped());
        assertEquals(0, scheduler.lastPurged());
        verify(archiver, never()).purgeOnce(any());
    }

    @Test
    @DisplayName("已有轮次在跑：本次跳过")
    void skipsWhenLocked() throws Exception {
        AlertNotifyRetryArchiveScheduler scheduler = new AlertNotifyRetryArchiveScheduler(archiver, metrics,
                RETENTION, INTERVAL, true);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<AlertNotifyRetryArchiveScheduler.RunResult> result = new AtomicReference<>();
        Thread holder = new Thread(() -> {
            scheduler.roundLock.lock();
            held.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                scheduler.roundLock.unlock();
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        try {
            result.set(scheduler.runOnce());
        } finally {
            release.countDown();
            holder.join(5000);
        }

        assertTrue(result.get().skipped(), "ReentrantLock 可重入，必须另一条线程持锁才算撞锁");
        verify(archiver, never()).purgeOnce(any());
    }

    @Test
    @DisplayName("整轮抛异常：不打死，记 archive.failed，下一轮照常往后排")
    void survivesFailureAndSchedulesNext() {
        when(archiver.purgeOnce(any())).thenThrow(new IllegalStateException("Communications link failure"));
        AlertNotifyRetryArchiveScheduler scheduler = new AlertNotifyRetryArchiveScheduler(archiver, metrics,
                RETENTION, INTERVAL, true);
        long before = System.currentTimeMillis();

        AlertNotifyRetryArchiveScheduler.RunResult result = scheduler.runOnce();

        assertFalse(result.success());
        assertEquals(0, result.deleted());
        assertEquals(0, scheduler.lastPurged());
        assertTrue(scheduler.nextRunEpochMilli() >= before + INTERVAL.toMillis(),
                "失败轮也要排下一轮，否则看起来像任务死了");
        assertEquals(1.0, failedCount());
        assertFalse(scheduler.inFlight(), "异常路径也要把锁放掉");
    }

    @Test
    @DisplayName("跑成功：删掉的条数记进 lastPurged，并计 purged 指标")
    void reportsDeleted() {
        when(archiver.purgeOnce(any())).thenReturn(7);
        AlertNotifyRetryArchiveScheduler scheduler = new AlertNotifyRetryArchiveScheduler(archiver, metrics,
                RETENTION, INTERVAL, true);

        AlertNotifyRetryArchiveScheduler.RunResult result = scheduler.runOnce();

        assertTrue(result.success());
        assertEquals(7, result.deleted());
        assertEquals(7, scheduler.lastPurged());
        assertTrue(scheduler.nextRunEpochMilli() > System.currentTimeMillis());
        assertEquals(30, scheduler.retention().toDays());
    }

    private double failedCount() {
        io.micrometer.core.instrument.Counter counter =
                registry.find("athena.alert.notify.retry.archive.failed").counter();
        return counter == null ? 0.0 : counter.count();
    }
}
