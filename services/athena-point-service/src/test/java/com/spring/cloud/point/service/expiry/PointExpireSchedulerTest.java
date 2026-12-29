package com.spring.cloud.point.service.expiry;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 过期任务：到期批次清零、写负流水、扣余额三步同生共死；重复跑不重复冲减；余额不够时不硬扣。
 */
class PointExpireSchedulerTest {

    private static final String ACCOUNT = "U-expire";

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_point")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
    }

    private JdbcTemplate jdbcTemplate;

    private DriverManagerDataSource dataSource;

    private PointExpireRepository repository;

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_lot");
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        repository = new PointExpireRepository(jdbcTemplate);
        registry = new SimpleMeterRegistry();
    }

    @Test
    @DisplayName("到期批次清零、写负流水、余额同步减少")
    void expiresLotAndWritesNegativeFlow() {
        seedFlow("order-created:1", 60);
        seedFlow("order-created:2", 40);
        long expiredId = seedLot("lot-expired", 60, -1);
        seedLot("lot-future", 40, 30);
        seedBalance(100);

        int done = expirer(200).expireOnce();

        assertEquals(1, done);
        assertTrue(repository.findExpired(java.time.LocalDateTime.now(), 10).stream()
                .noneMatch(lot -> lot.id() == expiredId), "已处理的批次不应再被扫出来");
        assertEquals(0, remaining(expiredId));
        assertEquals(40, balance());
        assertEquals(40, lotTotal(), "余额与批次合计仍然一致");
        Integer flow = jdbcTemplate.queryForObject(
                "SELECT count FROM point_flow WHERE message_id = ?", Integer.class, "point-expire:" + expiredId);
        assertEquals(-60, flow);
        assertEquals(60, registry.find(PointExpirer.EXPIRED_METRIC).counter().count());
        assertEquals(0, registry.find(PointExpirer.FAILED_METRIC).counter().count());
    }

    @Test
    @DisplayName("重复跑不重复冲减：流水幂等键挡住第二次")
    void doesNotExpireTwice() {
        long expiredId = seedLot("lot-expired", 60, -1);
        seedBalance(60);
        PointExpirer expirer = expirer(200);

        assertEquals(1, expirer.expireOnce());
        assertEquals(0, expirer.expireOnce(), "第二次没有可处理批次");

        Integer flows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_flow WHERE message_id = ?", Integer.class,
                "point-expire:" + expiredId);
        assertEquals(1, flows);
        assertEquals(0, balance());
        assertEquals(60, registry.find(PointExpirer.EXPIRED_METRIC).counter().count(), "指标不应重复累计");
    }

    @Test
    @DisplayName("余额不足以冲减到期批次：整批回滚，记 failed，余额不变负")
    void skipsWhenBalanceInsufficient() {
        long expiredId = seedLot("lot-expired", 80, -1);
        seedBalance(30);

        int done = expirer(200).expireOnce();

        assertEquals(0, done);
        assertEquals(80, remaining(expiredId), "回滚后批次剩余保持原值，等对账处理");
        assertEquals(30, balance());
        assertEquals(1, registry.find(PointExpirer.FAILED_METRIC).counter().count());
        assertEquals(0, registry.find(PointExpirer.EXPIRED_METRIC).counter().count());
        Integer flows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_flow WHERE message_id = ?", Integer.class,
                "point-expire:" + expiredId);
        assertEquals(0, flows, "失败不能留下只有流水没有余额变动的记录");
    }

    @Test
    @DisplayName("永不过期的批次（expire_at 为 NULL）不会被处理")
    void ignoresPermanentLots() {
        seedLot("lot-permanent", 50, null);
        seedBalance(50);

        assertEquals(0, expirer(200).expireOnce());
        assertEquals(50, lotTotal());
    }

    @Test
    @DisplayName("batch-size 限制单轮处理批次数")
    void respectsBatchSize() {
        for (int i = 0; i < 3; i++) {
            seedLot("lot-" + i, 10, -1);
        }
        seedBalance(30);

        assertEquals(2, expirer(2).expireOnce());
        assertEquals(10, lotTotal(), "只处理两批，剩一批留到下一轮");
    }

    @Test
    @DisplayName("调度器启停：间隔必须为正，启动后可停止")
    void schedulerStartsAndStops() {
        PointExpireScheduler scheduler = new PointExpireScheduler(expirer(200), metrics(), Duration.ofHours(1));
        assertFalse(scheduler.isRunning());
        scheduler.start();
        assertTrue(scheduler.isRunning());
        scheduler.stop();
        assertFalse(scheduler.isRunning());

        assertThrows(IllegalArgumentException.class,
                () -> new PointExpireScheduler(expirer(200), metrics(), Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> expirer(0));
    }

    @Test
    @DisplayName("心跳：每跑一轮轮数 +1，一轮失败也照记")
    void recordsHeartbeatEveryRound() {
        seedLot("lot-expired", 60, -1);
        seedBalance(60);
        PointExpireMetrics metrics = metrics();
        PointExpireScheduler scheduler = new PointExpireScheduler(expirer(200), metrics, Duration.ofHours(1));

        scheduler.expireSafely();

        assertEquals(1, runs());
        assertEquals(0, roundFailures(), "正常一轮不应记整轮失败");
        assertTrue(metrics.lastRunMillis() >= 0, "耗时应当被记录");
        assertEquals(60, registry.find(PointExpirer.EXPIRED_METRIC).counter().count());

        jdbcTemplate.execute("RENAME TABLE point_lot TO point_lot_offline");
        try {
            scheduler.expireSafely();
        } finally {
            jdbcTemplate.execute("RENAME TABLE point_lot_offline TO point_lot");
        }

        assertEquals(2, runs(), "失败的一轮也要计入轮数，否则看不出任务还活着");
        assertEquals(1, roundFailures());
    }

    @Test
    @DisplayName("心跳：没有 MeterRegistry 时降级，不抛异常")
    void runsWithoutMeterRegistry() {
        seedLot("lot-expired", 60, -1);
        seedBalance(60);
        PointExpireScheduler scheduler = new PointExpireScheduler(expirer(200), null, Duration.ofHours(1));

        scheduler.expireSafely();

        assertEquals(60, registry.find(PointExpirer.EXPIRED_METRIC).counter().count());
    }

    @Test
    @DisplayName("端点：一次没跑过时读数是 0，下一轮时间为空")
    void endpointReportsSnapshotBeforeAnyRound() {
        PointExpireEndpoint endpoint = endpoint(metrics());

        PointExpireEndpoint.Snapshot snapshot = endpoint.snapshot();

        assertFalse(snapshot.running(), "没 start 时定时器不算在跑");
        assertFalse(snapshot.inFlight());
        assertEquals(Duration.ofHours(1), snapshot.interval());
        assertEquals(200, snapshot.batchSize());
        assertEquals(0, snapshot.runs());
        assertEquals(0, snapshot.roundFailures());
        assertEquals(0, snapshot.lastExpiredBatches());
        assertNull(snapshot.nextRunAt());
    }

    @Test
    @DisplayName("端点：手动触发同步跑一轮，读数与真实余额一致")
    void endpointTriggersRoundAndReportsResult() {
        seedLot("lot-expired", 60, -1);
        seedBalance(100);
        PointExpireMetrics metrics = metrics();
        PointExpireEndpoint endpoint = endpoint(metrics);

        PointExpireEndpoint.TriggerResult result = endpoint.trigger();

        assertFalse(result.skipped());
        assertTrue(result.success());
        assertEquals(1, result.expiredBatches());
        assertEquals(40, balance(), "触发走的是真实过期链路");
        PointExpireEndpoint.Snapshot snapshot = endpoint.snapshot();
        assertEquals(1, snapshot.runs());
        assertEquals(1, snapshot.lastExpiredBatches());
        assertTrue(snapshot.nextRunAt() != null && snapshot.nextRunAt().toEpochMilli()
                > System.currentTimeMillis() - 1000, "下一轮时间应落在 now+interval 之后");
    }

    @Test
    @DisplayName("端点：已有一轮在跑时触发直接跳过，不改计数")
    void endpointSkipsWhileRoundInFlight() throws InterruptedException {
        PointExpireMetrics metrics = metrics();
        PointExpireScheduler scheduler = new PointExpireScheduler(expirer(200), metrics, Duration.ofHours(1));
        PointExpireEndpoint endpoint = new PointExpireEndpoint(scheduler, metrics, new PointExpireProperties());

        // 锁必须由另一个线程持有：ReentrantLock 在同线程内可重入，本线程持锁再 tryLock 会成功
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
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        try {
            assertTrue(scheduler.inFlight());
            PointExpireEndpoint.TriggerResult result = endpoint.trigger();

            assertTrue(result.skipped());
            assertFalse(result.success());
            assertEquals(0, endpoint.snapshot().runs(), "跳过的一轮不算跑过");
        } finally {
            release.countDown();
        }
        holder.join(5000);
        assertFalse(scheduler.inFlight());
    }

    @Test
    @DisplayName("端点：整轮抛异常返回 success=false，不向外抛")
    void endpointReportsFailureWithoutThrowing() {
        PointExpireMetrics metrics = metrics();
        PointExpireEndpoint endpoint = endpoint(metrics);

        jdbcTemplate.execute("RENAME TABLE point_lot TO point_lot_offline");
        PointExpireEndpoint.TriggerResult result;
        try {
            result = endpoint.trigger();
        } finally {
            jdbcTemplate.execute("RENAME TABLE point_lot_offline TO point_lot");
        }

        assertFalse(result.skipped());
        assertFalse(result.success());
        assertEquals(0, result.expiredBatches());
        PointExpireEndpoint.Snapshot snapshot = endpoint.snapshot();
        assertEquals(1, snapshot.roundFailures());
        assertTrue(snapshot.nextRunAt() != null, "失败的一轮也要排下一轮");
    }

    private PointExpireEndpoint endpoint(PointExpireMetrics metrics) {
        PointExpireScheduler scheduler = new PointExpireScheduler(expirer(200), metrics, Duration.ofHours(1));
        return new PointExpireEndpoint(scheduler, metrics, new PointExpireProperties());
    }

    private PointExpireMetrics metrics() {
        return new PointExpireMetrics(registry);
    }

    private double runs() {
        return registry.find(PointExpireMetrics.RUNS_METRIC).counter().count();
    }

    private double roundFailures() {
        return registry.find(PointExpireMetrics.FAILURES_METRIC).counter().count();
    }

    private PointExpirer expirer(int batchSize) {
        return new PointExpirer(repository, new DataSourceTransactionManager(dataSource), registry, batchSize);
    }

    private long seedLot(String messageId, int count, Integer expireInDays) {
        if (expireInDays == null) {
            jdbcTemplate.update("""
                    INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                    VALUES (?, ?, ?, ?, NULL, NOW(3))""", ACCOUNT, messageId, count, count);
        } else {
            jdbcTemplate.update("""
                    INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                    VALUES (?, ?, ?, ?, DATE_ADD(NOW(3), INTERVAL ? DAY), NOW(3))""",
                    ACCOUNT, messageId, count, count, expireInDays);
        }
        return jdbcTemplate.queryForObject("SELECT id FROM point_lot WHERE message_id = ?", Long.class, messageId);
    }

    private void seedFlow(String messageId, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES (?, ?, ?, NULL, NOW(3))""", messageId, ACCOUNT, count);
    }

    private void seedBalance(int count) {
        jdbcTemplate.update("INSERT INTO point_tbl(point_code, count) VALUES (?, ?)", ACCOUNT, count);
    }

    private int remaining(long lotId) {
        return jdbcTemplate.queryForObject("SELECT remaining FROM point_lot WHERE id = ?", Integer.class, lotId);
    }

    private int balance() {
        return jdbcTemplate.queryForObject(
                "SELECT count FROM point_tbl WHERE point_code = ?", Integer.class, ACCOUNT);
    }

    private int lotTotal() {
        return jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(remaining), 0) FROM point_lot WHERE point_code = ?", Integer.class, ACCOUNT);
    }

    private static void initSchema() {
        String script = readScript("docs/sql/point.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : script.split(";")) {
                String sql = Arrays.stream(rawSql.split("\n"))
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(Collectors.joining("\n"))
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化积分表失败", e);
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
        throw new IllegalStateException("未找到 " + relativePath + "，集成测试无法初始化表结构");
    }
}
