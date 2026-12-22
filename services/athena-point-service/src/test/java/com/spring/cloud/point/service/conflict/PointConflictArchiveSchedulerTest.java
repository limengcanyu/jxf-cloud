package com.spring.cloud.point.service.conflict;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 归档护栏与并发：保留窗口短于 7 天、间隔非正数都在构造期就抛；
 * 已有一轮在跑时再触发直接 {@code skipped}，不排队；失败轮也照样排下一轮。
 */
class PointConflictArchiveSchedulerTest {

    private PointConflictArchiver archiver;

    private PointConflictArchiveMetrics metrics;

    @BeforeEach
    void setUp() {
        archiver = mock(PointConflictArchiver.class);
        metrics = new PointConflictArchiveMetrics(new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("保留窗口短于 7 天：构造即抛")
    void rejectsShortRetention() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new PointConflictArchiveScheduler(archiver, metrics, Duration.ofDays(6), Duration.ofHours(1)));
        assertTrue(error.getMessage().contains("retention"));
    }

    @Test
    @DisplayName("跑批间隔非正数：构造即抛")
    void rejectsNonPositiveInterval() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new PointConflictArchiveScheduler(archiver, metrics, Duration.ofDays(90), Duration.ZERO));
        assertTrue(error.getMessage().contains("interval"));
    }

    @Test
    @DisplayName("跑一轮：删除行数、下一轮时间、耗时都回填")
    void recordsSuccessfulRound() {
        when(archiver.archiveOnce(any())).thenReturn(7);
        PointConflictArchiveScheduler scheduler = newScheduler();

        PointConflictArchiveScheduler.RunResult result = scheduler.runOnce();

        assertFalse(result.skipped());
        assertTrue(result.success());
        assertEquals(7, result.deleted());
        assertEquals(7, scheduler.lastDeleted());
        assertTrue(scheduler.nextRunEpochMilli() > System.currentTimeMillis());
        assertEquals(0L, metrics.failedRounds());
    }

    @Test
    @DisplayName("整轮抛异常：不往外抛，记 failed，下一轮时间照样刷新")
    void recordsFailedRound() {
        when(archiver.archiveOnce(any())).thenThrow(new IllegalStateException("表不存在"));
        PointConflictArchiveScheduler scheduler = newScheduler();

        PointConflictArchiveScheduler.RunResult result = scheduler.runOnce();

        assertFalse(result.success());
        assertEquals(0, result.deleted());
        assertEquals(0, scheduler.lastDeleted());
        assertEquals(1L, metrics.failedRounds());
        assertTrue(scheduler.nextRunEpochMilli() > System.currentTimeMillis(), "失败也要排下一轮");
    }

    @Test
    @DisplayName("已有一轮在跑：本次 skipped，不排队也不计数")
    void skipsWhenAnotherRoundInFlight() throws Exception {
        PointConflictArchiveScheduler scheduler = newScheduler();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            scheduler.roundLock.lock();
            locked.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                scheduler.roundLock.unlock();
            }
        }, "round-holder");
        holder.start();
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS), "占锁线程没起来");
            PointConflictArchiveScheduler.RunResult result = scheduler.runOnce();

            assertTrue(result.skipped());
            assertEquals(0, result.deleted());
            assertEquals(0L, metrics.failedRounds());
            assertEquals(0L, scheduler.nextRunEpochMilli(), "跳过的那次不写下一轮时间");
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }

    private PointConflictArchiveScheduler newScheduler() {
        return new PointConflictArchiveScheduler(archiver, metrics, Duration.ofDays(90), Duration.ofHours(1));
    }
}
