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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 归档管理端点：读操作给快照（读数与 Prometheus 同源），写操作同步跑一轮并回结果。
 */
class PointConflictArchiveEndpointTest {

    private PointConflictArchiver archiver;

    private PointConflictArchiveMetrics metrics;

    private PointConflictArchiveScheduler scheduler;

    private PointConflictArchiveEndpoint endpoint;

    @BeforeEach
    void setUp() {
        archiver = mock(PointConflictArchiver.class);
        metrics = new PointConflictArchiveMetrics(new SimpleMeterRegistry());
        scheduler = new PointConflictArchiveScheduler(archiver, metrics, Duration.ofDays(90), Duration.ofHours(1));
        PointConflictArchiveProperties properties = new PointConflictArchiveProperties();
        endpoint = new PointConflictArchiveEndpoint(scheduler, metrics, properties);
    }

    @Test
    @DisplayName("快照：保留窗口取自配置，没跑过时下一轮时间为空")
    void snapshotBeforeFirstRound() {
        PointConflictArchiveEndpoint.Snapshot snapshot = endpoint.snapshot();

        assertFalse(snapshot.running(), "测试里没 start()");
        assertFalse(snapshot.inFlight());
        assertEquals(Duration.ofDays(90), snapshot.retention());
        assertEquals(Duration.ofHours(1), snapshot.interval());
        assertEquals(0L, snapshot.deletedTotal());
        assertEquals(0L, snapshot.failedRounds());
        assertEquals(0L, snapshot.rows());
        assertEquals(0, snapshot.lastDeleted());
        assertNull(snapshot.nextRunAt());
    }

    @Test
    @DisplayName("触发：返回本轮删除行数，之后快照能看到下一轮时间")
    void triggerRunsOneRound() {
        when(archiver.archiveOnce(any())).thenReturn(3);

        PointConflictArchiveEndpoint.TriggerResult result = endpoint.trigger();

        assertFalse(result.skipped());
        assertTrue(result.success());
        assertEquals(3, result.deleted());
        PointConflictArchiveEndpoint.Snapshot snapshot = endpoint.snapshot();
        assertEquals(3, snapshot.lastDeleted());
        assertNotNull(snapshot.nextRunAt());
    }

    @Test
    @DisplayName("触发时已有一轮在跑：skipped=true，不执行")
    void triggerSkippedWhenInFlight() throws Exception {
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
        }, "endpoint-round-holder");
        holder.start();
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS), "占锁线程没起来");
            PointConflictArchiveEndpoint.TriggerResult result = endpoint.trigger();

            assertTrue(result.skipped());
            assertEquals(0, result.deleted());
            assertTrue(endpoint.snapshot().inFlight());
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }
}
