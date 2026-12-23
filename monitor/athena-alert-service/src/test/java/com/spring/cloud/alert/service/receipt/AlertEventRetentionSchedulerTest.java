package com.spring.cloud.alert.service.receipt;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 事件留存一轮的行为：关掉不做、撞锁跳过、整轮失败不打死且下一轮照排。
 *
 * <p>删除本身走真库（{@link AlertEventRetentionIntegrationTest}），这里只钉调度外壳。</p>
 */
class AlertEventRetentionSchedulerTest {

    private static final int DAYS = 180;

    private static final Duration INTERVAL = Duration.ofHours(24);

    private AlertEventRetentionService service;

    private AlertReceiptMetrics metrics;

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        service = mock(AlertEventRetentionService.class);
        metrics = new AlertReceiptMetrics(registry, mock(AlertReceiptRepository.class));
    }

    @Test
    @DisplayName("关掉清理：一轮什么都不做，也不碰库")
    void skipsWhenDisabled() {
        AlertEventRetentionScheduler scheduler = new AlertEventRetentionScheduler(service, metrics, DAYS,
                INTERVAL, false);

        AlertEventRetentionScheduler.RunResult result = scheduler.runOnce();

        assertTrue(result.skipped());
        assertEquals(0, scheduler.lastPurged());
        verify(service, never()).purgeOnce(any());
    }

    @Test
    @DisplayName("已有轮次在跑：本次跳过")
    void skipsWhenRoundInFlight() throws Exception {
        AlertEventRetentionScheduler scheduler = new AlertEventRetentionScheduler(service, metrics, DAYS,
                INTERVAL, true);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<AlertEventRetentionScheduler.RunResult> blocked = new AtomicReference<>();
        // ReentrantLock 可重入，必须另起一个线程持锁——同一个线程拿两次会直接拿到
        Thread holder = new Thread(() -> {
            scheduler.roundLock.lock();
            try {
                locked.countDown();
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                scheduler.roundLock.unlock();
            }
        });
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));

        try {
            blocked.set(scheduler.runOnce());
            assertTrue(scheduler.inFlight(), "锁还在别的轮次手里，这里应当如实反映");
        } finally {
            release.countDown();
            holder.join(5000);
        }

        assertTrue(blocked.get().skipped());
        verify(service, never()).purgeOnce(any());
    }

    @Test
    @DisplayName("整轮失败：不抛出去、记一次失败、下一轮照常排")
    void survivesFailure() {
        when(service.purgeOnce(any())).thenThrow(new IllegalStateException("Communications link failure"));
        AlertEventRetentionScheduler scheduler = new AlertEventRetentionScheduler(service, metrics, DAYS,
                INTERVAL, true);

        AlertEventRetentionScheduler.RunResult result = scheduler.runOnce();

        assertFalse(result.skipped());
        assertFalse(result.success());
        assertNull(result.result());
        assertEquals(0, scheduler.lastPurged());
        assertEquals(1.0, registry.find("athena.alert.event.retention.failed").counter().count());
        assertTrue(scheduler.nextRunEpochMilli() > System.currentTimeMillis(),
                "失败轮也必须排下一轮，否则 nextRunAt 会停在过去");
    }

    @Test
    @DisplayName("正常一轮：条数记在 lastPurged，下一轮时间往后排")
    void recordsOneRound() {
        when(service.purgeOnce(any())).thenReturn(
                new AlertEventRetentionService.PurgeResult(7, 2, Instant.now(), 1));
        AlertEventRetentionScheduler scheduler = new AlertEventRetentionScheduler(service, metrics, DAYS,
                INTERVAL, true);

        AlertEventRetentionScheduler.RunResult result = scheduler.runOnce();

        assertFalse(result.skipped());
        assertTrue(result.success());
        assertEquals(7, result.result().deletedEvents());
        assertEquals(7, scheduler.lastPurged());
        assertEquals(DAYS, scheduler.days());
        assertEquals(INTERVAL, scheduler.interval());
        assertTrue(scheduler.nextRunEpochMilli() > System.currentTimeMillis());
        assertEquals(0.0, registry.find("athena.alert.event.retention.failed").counter() == null
                ? 0.0 : registry.find("athena.alert.event.retention.failed").counter().count());
    }
}
