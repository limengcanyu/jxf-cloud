package com.spring.cloud.common.message.patrol;

import com.spring.cloud.common.message.MySqlOutboxSupport;
import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.store.JdbcOutboxStore;
import com.spring.cloud.common.message.store.OutboxStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补偿巡检：只读地找出「已经超期还没动」的消息，且不能把正常退避算成异常。
 *
 * <p>时间全部用相对现在的偏移造，避免写死日期后在半年后失效。</p>
 */
class OutboxPatrolTest {

    private static final Duration PENDING_STALE = Duration.ofMinutes(10);

    private static final Duration SENDING_STALE = Duration.ofMinutes(5);

    private JdbcTemplate jdbcTemplate;

    private JdbcOutboxStore outboxStore;

    private SimpleMeterRegistry registry;

    private OutboxPatrolMetrics metrics;

    @BeforeEach
    void setUp() {
        DataSource dataSource = MySqlOutboxSupport.dataSource();
        jdbcTemplate = MySqlOutboxSupport.jdbcTemplate(dataSource);
        MySqlOutboxSupport.clean(jdbcTemplate);
        outboxStore = new JdbcOutboxStore(jdbcTemplate, MySqlOutboxSupport.transactionTemplate(dataSource),
                "athena_outbox_message");
        registry = new SimpleMeterRegistry();
        metrics = new OutboxPatrolMetrics(registry);
    }

    @Test
    @DisplayName("PENDING 超期线：5 分钟前是正常退避不算，15 分钟前才算")
    void countsOnlyStalePending() {
        insert("p-fresh", OutboxStatus.PENDING, 5);
        insert("p-stale", OutboxStatus.PENDING, 15);
        insert("p-really-stale", OutboxStatus.PENDING, 16);

        patrol().inspectOnce();

        assertEquals(2, metrics.stale(OutboxStatus.PENDING));
        assertEquals(2.0, registry.get(OutboxPatrolMetrics.STALE_METRIC).tag("status", "pending").gauge().value());
        assertEquals(new OutboxPatrolMetrics.Snapshot(2, 0, 0, 0, 0, null), metrics.snapshot(),
                "管理端点读的快照要和指标一致");
    }

    @Test
    @DisplayName("SENDING 超期线：1 分钟前还在回收窗口内不算，10 分钟前算僵死锁")
    void countsOnlyStaleSending() {
        insert("s-fresh", OutboxStatus.SENDING, 1);
        insert("s-stale", OutboxStatus.SENDING, 10);

        patrol().inspectOnce();

        assertEquals(1, metrics.stale(OutboxStatus.SENDING));
        assertEquals(1.0, registry.get(OutboxPatrolMetrics.STALE_METRIC).tag("status", "sending").gauge().value());
    }

    @Test
    @DisplayName("死信滞留时长取最老那条：3 天前与 1 天前各一条，读数约 3 天")
    void reportsOldestDeadAge() {
        insert("dead-old", OutboxStatus.FAILED, 3 * 24 * 60);
        insert("dead-new", OutboxStatus.FAILED, 24 * 60);

        patrol().inspectOnce();

        long ageSeconds = metrics.deadAgeSeconds();
        long expected = Duration.ofDays(3).toSeconds();
        assertTrue(Math.abs(ageSeconds - expected) < 120, "死信滞留应约 3 天，实际 " + ageSeconds + " 秒");
        assertEquals(ageSeconds, (long) registry.get(OutboxPatrolMetrics.DEAD_AGE_METRIC).gauge().value());
    }

    @Test
    @DisplayName("没有死信时滞留时长为 0，不是缺值")
    void deadAgeIsZeroWithoutDeadLetters() {
        insert("p-stale", OutboxStatus.PENDING, 30);

        patrol().inspectOnce();

        assertEquals(0L, metrics.deadAgeSeconds());
    }

    @Test
    @DisplayName("只读：跑完一轮后每行的状态与 updated_at 都没变")
    void doesNotTouchRows() {
        insert("p-stale", OutboxStatus.PENDING, 30);
        insert("s-stale", OutboxStatus.SENDING, 30);
        insert("dead", OutboxStatus.FAILED, 30);
        String before = snapshot();

        patrol().inspectOnce();

        assertEquals(before, snapshot(), "巡检是只读的：不重投、不改状态、不删数据");
        assertEquals(0.0, metrics.failures());
    }

    @Test
    @DisplayName("表不存在时 scheduler 只记日志不抛出：一次数据库故障不能把任务打死")
    void schedulerToleratesMissingTable() {
        JdbcOutboxStore broken = new JdbcOutboxStore(jdbcTemplate, MySqlOutboxSupport.transactionTemplate(
                MySqlOutboxSupport.dataSource()), "athena_outbox_message_missing");
        OutboxPatrolScheduler scheduler = new OutboxPatrolScheduler(
                new OutboxPatrol(broken, metrics, PENDING_STALE, SENDING_STALE,
                        Duration.ofMinutes(5), Duration.ofSeconds(60)),
                metrics, Duration.ofMinutes(1).toMillis());

        assertDoesNotThrow(scheduler::inspectSafely);

        assertEquals(1.0, metrics.failures());
        assertEquals(1.0, registry.get(OutboxPatrolMetrics.FAILURES_METRIC).functionCounter().count());
        assertNotNull(metrics.snapshot().nextRunAt(), "失败轮也要写下一轮时间，否则看起来像巡检死了");
        assertEquals(1L, metrics.runs(), "失败轮也是心跳：一直失败不能被误判成停摆，两者处置不同");
    }

    @Test
    @DisplayName("单轮耗时：真测出来的，不是写死的 0")
    void measuresRunDuration() {
        OutboxPatrolScheduler scheduler = new OutboxPatrolScheduler(
                new OutboxPatrol(slowStore(300L, null), metrics, PENDING_STALE, SENDING_STALE,
                        Duration.ofMinutes(5), Duration.ofSeconds(60)),
                metrics, 60_000L);

        assertDoesNotThrow(scheduler::inspectSafely);

        long elapsed = metrics.snapshot().lastRunMillis();
        assertTrue(elapsed >= 250, "桩睡 300ms，实测应已接近，实际 " + elapsed);
        assertEquals(elapsed / 1000.0, registry.get(OutboxPatrolMetrics.DURATION_METRIC).gauge().value(), 0.001,
                "指标以秒为单位，端点以毫秒为单位");
        assertEquals(1L, metrics.runs());
        assertEquals(1.0, registry.get(OutboxPatrolMetrics.RUNS_METRIC).functionCounter().count(),
                "计数器导出为 athena_outbox_patrol_runs_total，停摆告警就靠它的增量");
    }

    @Test
    @DisplayName("失败轮也要记耗时：否则慢且一直失败的巡检看不出来")
    void measuresFailedRunDuration() {
        OutboxPatrolScheduler scheduler = new OutboxPatrolScheduler(
                new OutboxPatrol(slowStore(300L, new IllegalStateException("boom")), metrics, PENDING_STALE,
                        SENDING_STALE, Duration.ofMinutes(5), Duration.ofSeconds(60)),
                metrics, 60_000L);

        assertDoesNotThrow(scheduler::inspectSafely);

        assertEquals(1.0, metrics.failures());
        assertTrue(metrics.snapshot().lastRunMillis() >= 250,
                "失败轮也要有耗时，实际 " + metrics.snapshot().lastRunMillis());
    }

    @Test
    @DisplayName("心跳只数轮数：连跑三轮就是 3，与表里有没有超期行无关")
    void countsEveryRoundAsHeartbeat() {
        OutboxPatrolScheduler scheduler = new OutboxPatrolScheduler(patrol(), metrics, 60_000L);

        scheduler.inspectSafely();
        scheduler.inspectSafely();
        scheduler.inspectSafely();

        assertEquals(3L, metrics.runs());
        assertEquals(3.0, registry.get(OutboxPatrolMetrics.RUNS_METRIC).functionCounter().count());
        assertEquals(0L, metrics.stale(OutboxStatus.PENDING), "空表也要有心跳：巡检的活干的是「确认没有」");
    }

    @Test
    @DisplayName("nextRunAt：没跑过是 null，跑一轮后给出「本轮结束 + interval」")
    void reportsNextRunAt() {
        assertNull(metrics.snapshot().nextRunAt(), "一次都没跑过时不该编一个时间出来");

        OutboxPatrolScheduler scheduler = new OutboxPatrolScheduler(patrol(), metrics, 60_000L);
        Instant before = Instant.now();
        scheduler.inspectSafely();

        Instant nextRunAt = metrics.snapshot().nextRunAt();
        assertNotNull(nextRunAt);
        assertFalse(nextRunAt.isBefore(before.plusSeconds(55)), "应接近「现在 + interval」，实际 " + nextRunAt);
        assertTrue(nextRunAt.isBefore(Instant.now().plusSeconds(125)), "不该超出一个 interval 太多");
    }

    @Test
    @DisplayName("容器里没有 MeterRegistry 时降级为只写日志：不抛异常，失败轮数照记")
    void worksWithoutMeterRegistry() {
        OutboxPatrolMetrics noRegistry = new OutboxPatrolMetrics(null);
        JdbcOutboxStore broken = new JdbcOutboxStore(jdbcTemplate, MySqlOutboxSupport.transactionTemplate(
                MySqlOutboxSupport.dataSource()), "athena_outbox_message_missing");
        OutboxPatrolScheduler scheduler = new OutboxPatrolScheduler(
                new OutboxPatrol(broken, noRegistry, PENDING_STALE, SENDING_STALE,
                        Duration.ofMinutes(5), Duration.ofSeconds(60)),
                noRegistry, Duration.ofMinutes(1).toMillis());

        assertDoesNotThrow(scheduler::inspectSafely);

        assertEquals(1.0, noRegistry.failures(), "没有注册表也要能数失败轮数，否则日志里看不出频率");
    }

    @Test
    @DisplayName("装配校验：超期线必须分别大于退避上限与锁窗口，间隔必须为正")
    void rejectsMisconfiguredThresholds() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxPatrol(outboxStore, metrics, Duration.ofMinutes(5), SENDING_STALE,
                        Duration.ofMinutes(5), Duration.ofSeconds(60))).getMessage().contains("pending-stale"));

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxPatrol(outboxStore, metrics, PENDING_STALE, Duration.ofSeconds(60),
                        Duration.ofMinutes(5), Duration.ofSeconds(60))).getMessage().contains("sending-stale"));

        OutboxPatrol patrol = patrol();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OutboxPatrolScheduler(patrol, metrics, 0L)).getMessage().contains("interval"));
    }

    /**
     * 包一层慢存储：每次调用先睡一会儿，再决定转发或抛出。用来验证耗时是真测的。
     */
    private OutboxStore slowStore(long delayMillis, RuntimeException failure) {
        return (OutboxStore) Proxy.newProxyInstance(OutboxStore.class.getClassLoader(),
                new Class<?>[]{OutboxStore.class}, (proxy, method, args) -> {
                    Thread.sleep(delayMillis);
                    if (failure != null) {
                        throw failure;
                    }
                    return method.invoke(outboxStore, args);
                });
    }

    private OutboxPatrol patrol() {
        return new OutboxPatrol(outboxStore, metrics, PENDING_STALE, SENDING_STALE,
                Duration.ofMinutes(5), Duration.ofSeconds(60));
    }

    private void insert(String messageId, OutboxStatus status, int minutesAgo) {
        // 与生产写入同一条路径（JdbcOutboxStore.save 用 Timestamp.from(Instant)）。
        // 写 LocalDateTime 字面量等于假定 JVM 时区是上海：TZ=UTC 的机器上读回来会多出 8 小时，
        // 「3 天前的死信」被算成 64 小时。
        Timestamp at = Timestamp.from(Instant.now().minus(Duration.ofMinutes(minutesAgo)));
        jdbcTemplate.update("INSERT INTO athena_outbox_message(message_id, topic, payload, status, owner, "
                        + "retry_count, next_retry_at, last_error, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, NULL, 0, ?, NULL, ?, ?)",
                messageId, "topic", "{}", status.name(), at, at, at);
    }

    private String snapshot() {
        return jdbcTemplate.query("SELECT message_id, status, updated_at FROM athena_outbox_message ORDER BY id",
                rs -> {
                    StringBuilder builder = new StringBuilder();
                    while (rs.next()) {
                        builder.append(rs.getString("message_id")).append('|')
                                .append(rs.getString("status")).append('|')
                                .append(rs.getTimestamp("updated_at")).append('\n');
                    }
                    return builder.toString();
                });
    }
}
