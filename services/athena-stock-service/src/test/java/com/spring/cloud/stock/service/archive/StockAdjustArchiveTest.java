package com.spring.cloud.stock.service.archive;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import com.spring.cloud.stock.service.StockTimes;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 调整凭据归档：只删窗口外的盘点凭据，窗口内的一个都不能动。
 *
 * <p>不起 Spring 上下文：归档只有 JdbcTemplate 一个依赖。表用 {@code docs/sql/stock.sql} 建，
 * 与线上同一个脚本。</p>
 */
class StockAdjustArchiveTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_stock")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    private static final ZoneId ZONE = StockTimes.ZONE;

    static {
        MYSQL.start();
        initSchema();
    }

    private JdbcTemplate jdbcTemplate;

    private StockAdjustArchiveMetrics metrics;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM stock_adjust");
        metrics = new StockAdjustArchiveMetrics(new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("只删窗口外的凭据：400 天前删掉、200 天前与刚才保留")
    void deletesOnlyRowsOlderThanCutoff() {
        insert("a-400", 400);
        insert("a-200", 200);
        insert("a-now", 0);

        assertEquals(1, archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(365))));

        assertEquals(2, count());
        assertEquals(0, countOf("a-400"));
        assertEquals(1, countOf("a-200"), "365 天窗口内的一行都不能动");
        assertEquals(1, countOf("a-now"));
    }

    @Test
    @DisplayName("窗口外没有凭据时返回 0，表里一行不少")
    void doesNothingWhenNothingIsOld() {
        insert("a-1", 5);
        insert("a-2", 300);

        assertEquals(0, archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(365))));
        assertEquals(2, count());
    }

    @Test
    @DisplayName("分批与单轮上限：2500 条过期、batch=1000、maxBatches=2，一轮只删 2000，下一轮删完")
    void deletesInBatchesRespectingUpperBound() {
        for (int i = 0; i < 2500; i++) {
            insert("old-" + i, 400);
        }

        StockAdjustArchiver archiver = archiver(1000, 2);
        LocalDateTime cutoff = StockTimes.now().minus(Duration.ofDays(365));

        assertEquals(2000, archiver.archiveOnce(cutoff), "maxBatches=2、batch=1000，单轮上限就是 2000");
        assertEquals(500, count());
        assertEquals(500, archiver.archiveOnce(cutoff));
        assertEquals(0, count());
    }

    @Test
    @DisplayName("删不满一批就提前结束：300 条过期只跑一轮 DELETE")
    void stopsEarlyWhenAwaitingRowsAreFewerThanBatch() {
        for (int i = 0; i < 300; i++) {
            insert("old-" + i, 400);
        }
        CountingJdbcTemplate counting = new CountingJdbcTemplate(jdbcTemplate);
        StockAdjustArchiver archiver = new StockAdjustArchiver(counting, 1000, 20,
                new StockAdjustArchiveMetrics(new SimpleMeterRegistry()));

        assertEquals(300, archiver.archiveOnce(StockTimes.now().minus(Duration.ofDays(365))));
        assertEquals(1, counting.deletes, "删不满一批就该收工，不必跑满 maxBatches");
    }

    @Test
    @DisplayName("删除行数进 Counter、行数进 Gauge：5 条删 3 条后 rows=2")
    void recordsMetrics() {
        for (int i = 0; i < 3; i++) {
            insert("old-" + i, 400);
        }
        insert("recent-1", 300);
        insert("recent-2", 100);

        archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(365)));

        assertEquals(3.0, metrics.deletedCounter().count());
        assertEquals(2L, metrics.rows());
    }

    @Test
    @DisplayName("scheduler 按保留窗口删：400 天前的没了，300 天前的还在")
    void schedulerUsesRetentionWindow() {
        insert("too-old", 400);
        insert("just-inside", 300);

        StockAdjustArchiveScheduler scheduler = new StockAdjustArchiveScheduler(archiver(100, 10), metrics,
                Duration.ofDays(365), Duration.ofHours(24));
        scheduler.archiveSafely();

        assertEquals(0, countOf("too-old"));
        assertEquals(1, countOf("just-inside"));
    }

    @Test
    @DisplayName("表不存在时只记日志不抛出，失败计入 Counter")
    void schedulerToleratesMissingTable() {
        StockAdjustArchiver broken = new StockAdjustArchiver(jdbcTemplate, "stock_adjust_missing", 100, 10,
                metrics);
        StockAdjustArchiveScheduler scheduler = new StockAdjustArchiveScheduler(broken, metrics,
                Duration.ofDays(365), Duration.ofHours(24));

        assertDoesNotThrow(scheduler::archiveSafely);
        assertEquals(1.0, metrics.failedCounter().count());
        assertEquals(0.0, metrics.deletedCounter().count());
    }

    @Test
    @DisplayName("参数校验：批量/批数/表名写错拒绝装配；保留窗口短于 90 天拒绝装配")
    void rejectsInvalidConfiguration() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockAdjustArchiver(jdbcTemplate, 0, 10, metrics)).getMessage().contains("batch-size"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockAdjustArchiver(jdbcTemplate, 100, 0, metrics)).getMessage().contains("max-batches"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockAdjustArchiver(jdbcTemplate, "stock_adjust; DROP TABLE x", 100, 10, metrics))
                .getMessage().contains("表名"));

        StockAdjustArchiver archiver = archiver(100, 10);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockAdjustArchiveScheduler(archiver, metrics, Duration.ofDays(30), Duration.ofHours(1)))
                .getMessage().contains("retention"), "凭据是审计材料，30 天窗口应当被拒绝");
        assertDoesNotThrow(() -> new StockAdjustArchiveScheduler(archiver, metrics, Duration.ofDays(90),
                Duration.ofHours(1)));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockAdjustArchiveScheduler(archiver, metrics, Duration.ofDays(365), Duration.ZERO))
                .getMessage().contains("interval"));
    }

    @Test
    @DisplayName("端点：一次没跑过时读数是 0、下一轮时间为空")
    void endpointReportsSnapshotBeforeAnyRound() {
        StockAdjustArchiveEndpoint endpoint = endpoint(archiver(100, 10));

        StockAdjustArchiveEndpoint.Snapshot snapshot = endpoint.snapshot();

        assertFalse(snapshot.running(), "没 start 时定时器不算在跑");
        assertFalse(snapshot.inFlight());
        assertEquals(Duration.ofDays(365), snapshot.retention());
        assertEquals(0, snapshot.deletedTotal());
        assertEquals(0, snapshot.failedRounds());
        assertEquals(0, snapshot.rows());
        assertEquals(0, snapshot.lastDeleted());
        assertNull(snapshot.nextRunAt());
    }

    @Test
    @DisplayName("端点：手动触发同步跑一轮，窗口内的凭据一行不动")
    void endpointTriggersRoundAndReportsResult() {
        insert("too-old", 400);
        insert("just-inside", 200);
        StockAdjustArchiveEndpoint endpoint = endpoint(archiver(100, 10));

        StockAdjustArchiveEndpoint.TriggerResult result = endpoint.trigger();

        assertFalse(result.skipped());
        assertTrue(result.success());
        assertEquals(1, result.deleted());
        assertEquals(1, countOf("just-inside"));
        StockAdjustArchiveEndpoint.Snapshot snapshot = endpoint.snapshot();
        assertEquals(1, snapshot.deletedTotal());
        assertEquals(1, snapshot.rows());
        assertEquals(1, snapshot.lastDeleted());
        assertNotNull(snapshot.nextRunAt());
    }

    @Test
    @DisplayName("端点：已有一轮在跑时触发直接跳过，不删任何行")
    void endpointSkipsWhileRoundInFlight() throws InterruptedException {
        insert("too-old", 400);
        StockAdjustArchiveScheduler scheduler = new StockAdjustArchiveScheduler(archiver(100, 10), metrics,
                Duration.ofDays(365), Duration.ofHours(24));
        StockAdjustArchiveEndpoint endpoint = new StockAdjustArchiveEndpoint(scheduler, metrics,
                new StockAdjustArchiveProperties());

        // 锁必须由另一个线程持有：ReentrantLock 同线程可重入，本线程持锁再 tryLock 会成功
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
        }, "adjust-archive-holder");
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        try {
            assertTrue(scheduler.inFlight());
            StockAdjustArchiveEndpoint.TriggerResult result = endpoint.trigger();

            assertTrue(result.skipped());
            assertFalse(result.success());
            assertEquals(1, countOf("too-old"), "跳过的一轮不能删任何行");
            assertEquals(0, endpoint.snapshot().deletedTotal());
        } finally {
            release.countDown();
        }
        holder.join(5000);
        assertFalse(scheduler.inFlight());
    }

    @Test
    @DisplayName("端点：表缺失时返回 success=false，不向外抛，失败轮也排下一轮")
    void endpointReportsFailureWithoutThrowing() {
        StockAdjustArchiver broken = new StockAdjustArchiver(jdbcTemplate, "stock_adjust_missing", 100, 10,
                metrics);
        StockAdjustArchiveEndpoint endpoint = new StockAdjustArchiveEndpoint(
                new StockAdjustArchiveScheduler(broken, metrics, Duration.ofDays(365), Duration.ofHours(24)),
                metrics, new StockAdjustArchiveProperties());

        StockAdjustArchiveEndpoint.TriggerResult result = endpoint.trigger();

        assertFalse(result.skipped());
        assertFalse(result.success());
        assertEquals(0, result.deleted());
        assertEquals(1, endpoint.snapshot().failedRounds());
        assertNotNull(endpoint.snapshot().nextRunAt(), "失败的一轮也要排下一轮");
    }

    private StockAdjustArchiveEndpoint endpoint(StockAdjustArchiver archiver) {
        StockAdjustArchiveScheduler scheduler = new StockAdjustArchiveScheduler(archiver, metrics,
                Duration.ofDays(365), Duration.ofHours(24));
        return new StockAdjustArchiveEndpoint(scheduler, metrics, new StockAdjustArchiveProperties());
    }

    private StockAdjustArchiver archiver(int batchSize, int maxBatches) {
        return new StockAdjustArchiver(jdbcTemplate, batchSize, maxBatches, metrics);
    }

    private void insert(String adjustNo, int daysAgo) {
        jdbcTemplate.update("INSERT INTO stock_adjust(adjust_no, commodity_code, target_count, delta,"
                        + " balance_before, balance_after, reason, operator, created_at)"
                        + " VALUES (?, 'product-1', 100, 1, 99, 100, '盘点', 'tester', ?)",
                adjustNo, StockTimes.now().minusDays(daysAgo));
    }

    private int count() {
        Integer value = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM stock_adjust", Integer.class);
        return value == null ? -1 : value;
    }

    private int countOf(String adjustNo) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_adjust WHERE adjust_no = ?", Integer.class, adjustNo);
        return value == null ? -1 : value;
    }

    /**
     * 数一数真正发出去了几条 DELETE：用来钉「删不满一批就收工」，光看删除行数看不出跑了几轮。
     */
    private static final class CountingJdbcTemplate extends JdbcTemplate {

        private int deletes;

        private CountingJdbcTemplate(JdbcTemplate source) {
            super(source.getDataSource());
        }

        @Override
        public int update(String sql, Object... args) {
            if (sql.startsWith("DELETE")) {
                deletes++;
            }
            return super.update(sql, args);
        }
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/stock.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = rawSql.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .reduce("", (left, right) -> left + "\n" + right)
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化库存表失败", e);
        }
    }

    private static String readScript(String relativePath) {
        Path[] candidates = {Path.of(relativePath), Path.of("../../" + relativePath),
                Path.of("../../../" + relativePath)};
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException e) {
                    throw new IllegalStateException("读取 " + candidate + " 失败", e);
                }
            }
        }
        throw new IllegalStateException("未找到 " + relativePath);
    }
}
