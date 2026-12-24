package com.spring.cloud.common.message.archive;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import com.spring.cloud.common.message.model.OutboxStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * outbox 表归档：只删已投递成功且超过保留窗口的行，别的状态一条都不能动。
 *
 * <p>时间全部用相对现在的偏移造，避免写死日期后失效。</p>
 */
class OutboxArchiveTest {

    private static final Duration RETENTION = Duration.ofDays(30);

    private static final String TABLE = "athena_outbox_message";

    private JdbcTemplate jdbcTemplate;

    private OutboxArchiveMetrics metrics;

    @BeforeEach
    void setUp() {
        jdbcTemplate = MySqlOutboxSupport.jdbcTemplate(MySqlOutboxSupport.dataSource());
        MySqlOutboxSupport.clean(jdbcTemplate);
        metrics = new OutboxArchiveMetrics();
    }

    @Test
    @DisplayName("只删窗口外的 SENT：比 30 天早一分钟的删，晚一分钟的保留")
    void deletesOnlyExpiredSent() {
        insert("sent-old", OutboxStatus.SENT, RETENTION.plusMinutes(1));
        insert("sent-boundary", OutboxStatus.SENT, RETENTION.minusMinutes(1));
        insert("sent-recent", OutboxStatus.SENT, Duration.ofDays(10));

        int deleted = archiver(10, 1).archiveOnce(Instant.now(), RETENTION);

        assertEquals(1, deleted, "只有刚好越过 30 天的那条该被删");
        assertEquals(List.of("sent-boundary", "sent-recent"), remainingIds());
    }

    @Test
    @DisplayName("PENDING / SENDING / FAILED 的老行一条都不删：死信要留给人工看")
    void keepsLiveAndDeadRows() {
        insert("pending-old", OutboxStatus.PENDING, Duration.ofDays(40));
        insert("sending-old", OutboxStatus.SENDING, Duration.ofDays(40));
        insert("failed-old", OutboxStatus.FAILED, Duration.ofDays(40));
        insert("sent-old", OutboxStatus.SENT, Duration.ofDays(40));

        assertEquals(1, archiver(10, 1).archiveOnce(Instant.now(), RETENTION), "只有那一条 SENT 该被删");
        assertEquals(List.of("failed-old", "pending-old", "sending-old"), remainingIds());
    }

    @Test
    @DisplayName("分批：batch=2、maxBatches=3，7 条过期一轮删 6 条，下一次删完")
    void deletesInBatches() {
        for (int i = 0; i < 7; i++) {
            insert("sent-" + i, OutboxStatus.SENT, Duration.ofDays(40));
        }
        OutboxArchiver archiver = archiver(2, 3);

        assertEquals(6, archiver.archiveOnce(Instant.now(), RETENTION), "单轮上限 = batch(2) × maxBatches(3)");
        assertEquals(1, archiver.archiveOnce(Instant.now(), RETENTION));
        assertEquals(0, archiver.archiveOnce(Instant.now(), RETENTION));
        assertTrue(remainingIds().isEmpty());
    }

    @Test
    @DisplayName("窗口外没有行时返回 0，且不误删窗口内的行")
    void returnsZeroWhenNothingExpired() {
        insert("sent-recent", OutboxStatus.SENT, Duration.ofDays(5));

        assertEquals(0, archiver(10, 20).archiveOnce(Instant.now(), RETENTION));
        assertEquals(List.of("sent-recent"), remainingIds());
    }

    @Test
    @DisplayName("指标：删除行数累计、行数每轮采样、失败单独计数")
    void recordsMetrics() {
        insert("sent-old", OutboxStatus.SENT, Duration.ofDays(40));
        insert("sent-recent", OutboxStatus.SENT, Duration.ofDays(1));
        OutboxArchiveScheduler scheduler = scheduler(archiver(10, 20));

        scheduler.archiveSafely();

        assertEquals(1.0, metrics.deletedTotal());
        assertEquals(1.0, metrics.rows(), "删完还剩一条窗口内的");
        assertEquals(0.0, metrics.failureTotal());
        assertEquals(new OutboxArchiveMetrics.Snapshot(1, 0, 1, metrics.snapshot().nextRunAt()), metrics.snapshot(),
                "管理端点读的快照要和指标一致");
    }

    @Test
    @DisplayName("表不存在时 scheduler 只记日志不抛出：一次数据库故障不能把任务打死")
    void schedulerToleratesMissingTable() {
        OutboxArchiver broken = new OutboxArchiver(jdbcTemplate, "athena_outbox_message_missing", 10, 20);
        OutboxArchiveScheduler scheduler = scheduler(broken);

        assertDoesNotThrow(scheduler::archiveSafely);

        assertEquals(1.0, metrics.failureTotal());
        assertEquals(0.0, metrics.deletedTotal());
        assertNotNull(metrics.snapshot().nextRunAt(), "失败轮也要写下一轮时间，否则看起来像归档任务死了");
    }

    @Test
    @DisplayName("nextRunAt：没跑过是 null，跑一轮后给出「本轮结束 + interval」")
    void reportsNextRunAt() {
        assertNull(metrics.snapshot().nextRunAt(), "一次都没跑过时不该编一个时间出来");

        OutboxArchiveScheduler scheduler = scheduler(archiver(10, 20));
        Instant before = Instant.now();
        scheduler.archiveSafely();

        Instant nextRunAt = metrics.snapshot().nextRunAt();
        assertNotNull(nextRunAt);
        assertFalse(nextRunAt.isBefore(before.plus(Duration.ofMinutes(55))), "interval 是 1 小时，实际 " + nextRunAt);
        assertTrue(nextRunAt.isBefore(Instant.now().plus(Duration.ofMinutes(65))), "不该超出一个 interval 太多");
    }

    @Test
    @DisplayName("scheduler 跑一轮就是按 retention 算 cutoff：31 天前没了、29 天前还在")
    void schedulerUsesRetention() {
        insert("sent-31d", OutboxStatus.SENT, Duration.ofDays(31));
        insert("sent-29d", OutboxStatus.SENT, Duration.ofDays(29));

        scheduler(archiver(10, 20)).archiveSafely();

        assertEquals(List.of("sent-29d"), remainingIds());
        assertEquals(1.0, metrics.deletedTotal());
    }

    @Test
    @DisplayName("分档：7 天窗口的 topic 提前删，其余 topic 仍按默认 30 天")
    void deletesShortWindowTopicEarlier() {
        insert("order-8d", OutboxStatus.SENT, Duration.ofDays(8), "order.created");
        insert("order-5d", OutboxStatus.SENT, Duration.ofDays(5), "order.created");
        insert("point-40d", OutboxStatus.SENT, Duration.ofDays(40), "point.flow");
        insert("point-10d", OutboxStatus.SENT, Duration.ofDays(10), "point.flow");
        OutboxArchiver archiver = new OutboxArchiver(jdbcTemplate, TABLE, 10, 20,
                Map.of("order.created", Duration.ofDays(7)));

        assertEquals(2, archiver.archiveOnce(Instant.now(), RETENTION), "order-8d 与 point-40d 各删一条");
        assertEquals(List.of("order-5d", "point-10d"), remainingIds(),
                "order-5d 在 7 天窗口内要留；point-10d 在默认 30 天窗口内也要留");
    }

    @Test
    @DisplayName("分档：90 天窗口的 topic 不会被默认档在 30 天删掉")
    void keepsLongWindowTopic() {
        insert("audit-40d", OutboxStatus.SENT, Duration.ofDays(40), "audit.topic");
        insert("order-40d", OutboxStatus.SENT, Duration.ofDays(40), "order.created");
        OutboxArchiver archiver = new OutboxArchiver(jdbcTemplate, TABLE, 10, 20,
                Map.of("audit.topic", Duration.ofDays(90)));

        assertEquals(1, archiver.archiveOnce(Instant.now(), RETENTION), "只该删默认档里那条");
        assertEquals(List.of("audit-40d"), remainingIds(),
                "默认档如果没排除已配置的 topic，这条 40 天的审计凭证会被误删");
    }

    @Test
    @DisplayName("预算是共享的：覆盖档吃完 maxBatches，默认档本轮不动、下一轮再删")
    void sharesBatchBudgetAcrossTopics() {
        for (int i = 0; i < 10; i++) {
            insert("hot-" + i, OutboxStatus.SENT, Duration.ofDays(8), "order.created");
        }
        insert("cold-old", OutboxStatus.SENT, Duration.ofDays(40), "point.flow");
        OutboxArchiver archiver = new OutboxArchiver(jdbcTemplate, TABLE, 10, 1,
                Map.of("order.created", Duration.ofDays(7)));

        assertEquals(10, archiver.archiveOnce(Instant.now(), RETENTION), "一轮只有 1 批，全给积压的热 topic");
        assertEquals(List.of("cold-old"), remainingIds(), "默认档本轮没分到预算");

        assertEquals(1, archiver.archiveOnce(Instant.now(), RETENTION));
        assertTrue(remainingIds().isEmpty());
    }

    @Test
    @DisplayName("配置校验：批量、批数、保留窗口、间隔、表名非法一律拒绝构造")
    void rejectsMisconfiguredOptions() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxArchiver(jdbcTemplate, TABLE, 0, 20)).getMessage().contains("batch-limit"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxArchiver(jdbcTemplate, TABLE, 10, 0)).getMessage().contains("max-batches"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxArchiver(jdbcTemplate, "athena; DROP TABLE x", 10, 20))
                .getMessage().contains("outbox-table"));

        OutboxArchiver archiver = archiver(10, 20);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxArchiveScheduler(archiver, metrics, Duration.ofHours(1), 60_000L))
                .getMessage().contains("retention"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxArchiveScheduler(archiver, metrics, RETENTION, 0L))
                .getMessage().contains("interval"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxArchiver(jdbcTemplate, TABLE, 10, 20, Map.of(" ", Duration.ofDays(7))))
                .getMessage().contains("topic"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxArchiver(jdbcTemplate, TABLE, 10, 20,
                        Map.of("order.created", Duration.ofHours(1))))
                .getMessage().contains("retention-by-topic"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> archiver.archiveOnce(Instant.now(), Duration.ofHours(1)))
                .getMessage().contains("retention"), "默认窗口的下限在调用时也要校验");
    }

    @Test
    @DisplayName("MeterBinder 绑定：两个计数 + 一个行数 Gauge，取值跟着读数走")
    void bindsMeters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new OutboxArchiveMetricsBinder(metrics).bindTo(registry);
        insert("sent-old", OutboxStatus.SENT, Duration.ofDays(40));

        scheduler(archiver(10, 20)).archiveSafely();

        assertEquals(1.0, registry.get(OutboxArchiveMetrics.ARCHIVE_METRIC).tag("result", "deleted")
                .functionCounter().count());
        assertEquals(0.0, registry.get(OutboxArchiveMetrics.ARCHIVE_METRIC).tag("result", "failed")
                .functionCounter().count());
        assertEquals(0.0, registry.get(OutboxArchiveMetrics.ROWS_METRIC).gauge().value());
    }

    private OutboxArchiver archiver(int batchLimit, int maxBatches) {
        return new OutboxArchiver(jdbcTemplate, TABLE, batchLimit, maxBatches);
    }

    private OutboxArchiveScheduler scheduler(OutboxArchiver archiver) {
        return new OutboxArchiveScheduler(archiver, metrics, RETENTION, Duration.ofHours(1).toMillis());
    }

    private void insert(String messageId, OutboxStatus status, Duration ago) {
        insert(messageId, status, ago, "topic");
    }

    private void insert(String messageId, OutboxStatus status, Duration ago, String topic) {
        // 与生产写入同一条路径（JdbcOutboxStore.save 用 Timestamp.from(Instant)）：
        // 这里若改用 LocalDateTime 字面量，就假定了 JVM 时区是上海，
        // 在 TZ=UTC 的机器上「30 天前」会被算成「30 天前 +8 小时」，归档一条都删不掉。
        Timestamp at = Timestamp.from(Instant.now().minus(ago));
        jdbcTemplate.update("INSERT INTO athena_outbox_message(message_id, topic, payload, status, owner, "
                        + "retry_count, next_retry_at, last_error, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NULL, 0, ?, NULL, ?, ?)",
                messageId, topic, "{}", status.name(), at, at, at);
    }

    private List<String> remainingIds() {
        return jdbcTemplate.queryForList("SELECT message_id FROM athena_outbox_message ORDER BY message_id",
                String.class);
    }
}
