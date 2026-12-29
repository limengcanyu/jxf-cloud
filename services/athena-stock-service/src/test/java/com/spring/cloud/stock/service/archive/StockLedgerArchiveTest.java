package com.spring.cloud.stock.service.archive;

import com.spring.cloud.stock.service.reconcile.StockReconcileRepository;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport;
import com.spring.cloud.stock.service.reconcile.StockReconcileRounds;
import com.spring.cloud.stock.service.reconcile.StockReconciler;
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
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.List;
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
 * 账本归档：删窗口外的旧账，但每个商品的最后一行必须留下。
 *
 * <p>最关键的一条不是「删了多少」，而是「删完对账还准不准」——账本是余额的推导依据，
 * 删错一行，四条检查当场开始说谎。</p>
 */
class StockLedgerArchiveTest {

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

    private StockLedgerArchiveMetrics metrics;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM stock_ledger");
        jdbcTemplate.update("DELETE FROM stock_tbl");
        jdbcTemplate.update("DELETE FROM stock_deduct");
        metrics = new StockLedgerArchiveMetrics(new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("只删旧账，但每个商品的最后一行一定留下")
    void keepsLastRowPerCommodity() {
        // product-1：三笔全在窗口外，只能删前两笔，末笔必须留着当账实基准
        ledger("product-1", "IN", 100, 100, "opening-product-1", 400);
        ledger("product-1", "OUT", -10, 90, "deduct-a", 300);
        ledger("product-1", "OUT", -10, 80, "deduct-b", 200);
        // product-2：都在窗口内，一行不动
        ledger("product-2", "IN", 50, 50, "opening-product-2", 100);
        ledger("product-2", "OUT", -5, 45, "deduct-c", 90);

        assertEquals(2, archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(180))));

        assertEquals(1, countOf("product-1"), "三行只剩末笔一行");
        assertEquals(1, countOfRef("deduct-b"), "末笔（balance_after=80）必须还在");
        assertEquals(0, countOfRef("opening-product-1"));
        assertEquals(0, countOfRef("deduct-a"));
        assertEquals(2, countOf("product-2"), "窗口内的行一行不动");
    }

    @Test
    @DisplayName("只有一行且远在窗口外的商品：也照样留着，否则它会被对账报成「从未记账」")
    void keepsSoleRowOfQuietCommodity() {
        ledger("product-quiet", "IN", 30, 30, "opening-product-quiet", 500);

        assertEquals(0, archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(180))));

        assertEquals(1, countOf("product-quiet"));
    }

    @Test
    @DisplayName("删完旧账，对账四条仍然零误报")
    void archiveKeepsAllChecksClean() {
        stock("product-1", 80);
        ledger("product-1", "IN", 100, 100, "opening-product-1", 400);
        ledger("product-1", "OUT", -10, 90, "deduct-a", 300);
        ledger("product-1", "OUT", -10, 80, "deduct-b", 200);
        // 开账时间就是 400 天前那条账；窗口外的扣减记录必须和它一样古老，才不构成「扣减无账」
        deduct("deduct-a", "product-1", 10, 300);
        deduct("deduct-b", "product-1", 10, 200);

        archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(180)));

        StockReconciler reconciler = new StockReconciler(new StockReconcileRepository(jdbcTemplate),
                new SimpleMeterRegistry(), 20);
        StockReconcileReport report = reconciler.reconcileOnce();

        assertTrue(report.balanceMismatches().isEmpty(),
                "末笔快照还在，账实必须仍然一致：" + report.balanceMismatches());
        assertTrue(report.brokenLinks().isEmpty(), "幸存段自洽，账链不该报断：" + report.brokenLinks());
        assertTrue(report.deductsWithoutLedger().isEmpty(), "账本行还在的扣减不该报漏账："
                + report.deductsWithoutLedger());
        assertTrue(report.missingLedger().isEmpty(), "每个商品都留着末笔，不该报从未记账："
                + report.missingLedger());
        assertEquals(0, report.total());
    }

    @Test
    @DisplayName("分批生效：batch=2、maxBatches=2 时 5 条可删的行一轮只删 4 条")
    void deletesInBatches() {
        // 6 行同商品全过期，末笔保留 → 可删 5 行
        for (int i = 0; i < 6; i++) {
            ledger("product-1", "OUT", -1, 99 - i, "deduct-" + i, 300 - i);
        }

        StockLedgerArchiver archiver = archiver(2, 2);
        LocalDateTime cutoff = StockTimes.now().minus(Duration.ofDays(180));

        assertEquals(4, archiver.archiveOnce(cutoff), "maxBatches=2、batch=2，单轮上限就是 4");
        assertEquals(2, countOf("product-1"));
        assertEquals(1, archiver.archiveOnce(cutoff));
        assertEquals(1, countOf("product-1"), "只剩末笔");
        assertEquals(1, countOfRef("deduct-5"));
    }

    @Test
    @DisplayName("窗口外没有行时返回 0")
    void doesNothingWhenNothingIsOld() {
        ledger("product-1", "IN", 10, 10, "opening-product-1", 10);
        ledger("product-1", "OUT", -5, 5, "deduct-a", 5);

        assertEquals(0, archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(180))));
        assertEquals(2, countOf("product-1"));
    }

    @Test
    @DisplayName("删除行数进 Counter、行数进 Gauge")
    void recordsMetrics() {
        ledger("product-1", "IN", 100, 100, "opening-product-1", 400);
        ledger("product-1", "OUT", -10, 90, "deduct-a", 300);
        ledger("product-2", "IN", 20, 20, "opening-product-2", 400);

        archiver(100, 10).archiveOnce(StockTimes.now().minus(Duration.ofDays(180)));

        assertEquals(1.0, metrics.deletedCounter().count(),
                "product-1 的第一笔被删；product-2 只有一行，作为末笔必须留下");
        assertEquals(2L, metrics.rows(), "product-1 的末笔 + product-2 的唯一一行");
    }

    @Test
    @DisplayName("scheduler 按保留窗口删；失败时只记日志不抛出")
    void schedulerUsesWindowAndToleratesMissingTable() {
        ledger("product-1", "IN", 100, 100, "opening-product-1", 400);
        ledger("product-1", "OUT", -10, 90, "deduct-a", 30);

        StockLedgerArchiveScheduler scheduler = new StockLedgerArchiveScheduler(archiver(100, 10), metrics,
                Duration.ofDays(180), Duration.ofHours(6));
        scheduler.archiveSafely();

        assertEquals(1, countOf("product-1"));
        assertEquals(1, countOfRef("deduct-a"));

        StockLedgerArchiver broken = new StockLedgerArchiver(jdbcTemplate, "stock_ledger_missing", 100, 10,
                metrics);
        StockLedgerArchiveScheduler brokenScheduler = new StockLedgerArchiveScheduler(broken, metrics,
                Duration.ofDays(180), Duration.ofHours(6));
        assertDoesNotThrow(brokenScheduler::archiveSafely);
        assertEquals(1.0, metrics.failedCounter().count(), "失败必须计数，否则「删不动」在监控上看不出来");
    }

    @Test
    @DisplayName("参数校验：批量/批数/表名/保留窗口/间隔写错一律拒绝装配")
    void rejectsInvalidConfiguration() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockLedgerArchiver(jdbcTemplate, 0, 10, metrics)).getMessage().contains("batch-size"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockLedgerArchiver(jdbcTemplate, 100, 0, metrics)).getMessage().contains("max-batches"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockLedgerArchiver(jdbcTemplate, "stock_ledger; DROP TABLE x", 100, 10, metrics))
                .getMessage().contains("表名"));

        StockLedgerArchiver archiver = archiver(100, 10);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockLedgerArchiveScheduler(archiver, metrics, Duration.ofDays(3),
                        Duration.ofHours(6))).getMessage().contains("retention"),
                "账本是审计材料，3 天的窗口一定是配错了");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new StockLedgerArchiveScheduler(archiver, metrics, Duration.ofDays(180), Duration.ZERO))
                .getMessage().contains("interval"));
    }

    @Test
    @DisplayName("端点：没跑过时读数为 0，下一轮时间为空；手动触发后与真实表一致")
    void endpointReportsAndTriggers() {
        StockLedgerArchiveEndpoint endpoint = endpointOf(archiver(100, 10), Duration.ofDays(180));

        StockLedgerArchiveEndpoint.Snapshot before = endpoint.snapshot();
        assertFalse(before.running());
        assertFalse(before.inFlight());
        assertEquals(Duration.ofDays(180), before.retention());
        assertEquals(0, before.deletedTotal());
        assertEquals(0, before.failedRounds());
        assertEquals(0, before.rows());
        assertNull(before.nextRunAt());

        ledger("product-1", "IN", 100, 100, "opening-product-1", 400);
        ledger("product-1", "OUT", -10, 90, "deduct-a", 300);
        ledger("product-1", "OUT", -10, 80, "deduct-b", 30);

        StockLedgerArchiveEndpoint.TriggerResult result = endpoint.trigger();

        assertFalse(result.skipped());
        assertTrue(result.success());
        assertEquals(2, result.deleted(), "只剩最近那笔");
        assertEquals(1, countOf("product-1"));
        StockLedgerArchiveEndpoint.Snapshot after = endpoint.snapshot();
        assertEquals(2, after.deletedTotal());
        assertEquals(1, after.rows());
        assertEquals(2, after.lastDeleted());
        assertNotNull(after.nextRunAt());
    }

    @Test
    @DisplayName("端点：已有一轮在跑时触发直接跳过，一行都不删")
    void endpointSkipsWhileRoundInFlight() throws InterruptedException {
        ledger("product-1", "IN", 100, 100, "opening-product-1", 400);
        ledger("product-1", "OUT", -10, 90, "deduct-a", 300);
        StockLedgerArchiveScheduler scheduler = new StockLedgerArchiveScheduler(archiver(100, 10), metrics,
                Duration.ofDays(180), Duration.ofHours(6));
        StockLedgerArchiveEndpoint endpoint = new StockLedgerArchiveEndpoint(scheduler, metrics,
                new StockLedgerArchiveProperties());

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
        }, "ledger-archive-holder");
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        try {
            assertTrue(scheduler.inFlight());
            StockLedgerArchiveEndpoint.TriggerResult result = endpoint.trigger();

            assertTrue(result.skipped());
            assertFalse(result.success());
            assertEquals(2, countOf("product-1"), "跳过的一轮不能删任何行");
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
        StockLedgerArchiver broken = new StockLedgerArchiver(jdbcTemplate, "stock_ledger_missing", 100, 10,
                metrics);
        StockLedgerArchiveEndpoint endpoint = endpointOf(broken, Duration.ofDays(180));

        StockLedgerArchiveEndpoint.TriggerResult result = endpoint.trigger();

        assertFalse(result.skipped());
        assertFalse(result.success());
        assertEquals(0, result.deleted());
        StockLedgerArchiveEndpoint.Snapshot snapshot = endpoint.snapshot();
        assertEquals(1, snapshot.failedRounds());
        assertNotNull(snapshot.nextRunAt(), "失败的一轮也要排下一轮");
    }

    @Test
    @DisplayName("对账点名过的账链断点：窗口外也留着，别的非末笔行照删")
    void keepsRowNamedByReconciler() {
        ledger("product-1", "IN", 100, 100, "opening-p1", 400);
        ledger("product-1", "OUT", -10, 95, "deduct-x", 300);
        ledger("product-1", "OUT", -10, 80, "deduct-y", 200);
        StockReconcileRounds rounds = new StockReconcileRounds();
        rounds.record(reportWithBrokenLink(idOfRef("deduct-x")), 5);
        StockLedgerArchiver archiver = new StockLedgerArchiver(jdbcTemplate, 100, 10, metrics, rounds);

        assertEquals(1, archiver.archiveOnce(StockTimes.now().minus(Duration.ofDays(180))));

        assertEquals(1, countOfRef("deduct-x"), "对账刚指认的那一行必须还在，否则第二天查不下去");
        assertEquals(0, countOfRef("opening-p1"), "没被点名的非末笔行照删");
        assertEquals(1, countOfRef("deduct-y"), "末笔一如既往地留着");
        assertEquals(1, archiver.lastProtected());
    }

    @Test
    @DisplayName("最近一轮是失败轮：保护集合取的是最近一个成功轮，不能被清空")
    void failureRoundDoesNotClearProtection() {
        ledger("product-1", "IN", 100, 100, "opening-p1", 400);
        ledger("product-1", "OUT", -10, 95, "deduct-x", 300);
        ledger("product-1", "OUT", -10, 80, "deduct-y", 200);
        StockReconcileRounds rounds = new StockReconcileRounds();
        rounds.record(reportWithBrokenLink(idOfRef("deduct-x")), 5);
        rounds.recordFailure("Table 'seata_stock.stock_ledger' doesn't exist", 3);
        StockLedgerArchiver archiver = new StockLedgerArchiver(jdbcTemplate, 100, 10, metrics, rounds);

        assertEquals(1, archiver.archiveOnce(StockTimes.now().minus(Duration.ofDays(180))));

        assertEquals(1, countOfRef("deduct-x"), "失败轮没有结论，不该把上一轮的证据放走");
        assertEquals(1, archiver.lastProtected());
    }

    @Test
    @DisplayName("从来没跑过对账：一行都不多留，与改造前完全一样")
    void noRoundsMeansNoProtection() {
        ledger("product-1", "IN", 100, 100, "opening-p1", 400);
        ledger("product-1", "OUT", -10, 90, "deduct-a", 300);
        ledger("product-1", "OUT", -10, 80, "deduct-b", 200);

        StockLedgerArchiver archiver = archiver(100, 10);

        assertEquals(2, archiver.archiveOnce(StockTimes.now().minus(Duration.ofDays(180))));
        assertEquals(0, archiver.lastProtected(), "没有结论就没有保护，不假装知道哪些行重要");
        assertEquals(1, countOf("product-1"));
    }

    private StockLedgerArchiveEndpoint endpointOf(StockLedgerArchiver archiver, Duration retention) {
        StockLedgerArchiveScheduler scheduler = new StockLedgerArchiveScheduler(archiver, metrics, retention,
                Duration.ofHours(6));
        return new StockLedgerArchiveEndpoint(scheduler, metrics, new StockLedgerArchiveProperties());
    }

    private StockLedgerArchiver archiver(int batchSize, int maxBatches) {
        return new StockLedgerArchiver(jdbcTemplate, batchSize, maxBatches, metrics);
    }

    @Test
    @DisplayName("cutoff 精确到毫秒：早一毫秒删、正好等于留，两个方向都钉住")
    void cutoffIsExactToMillisRegardlessOfJvmZone() {
        // 固定时刻、不取 now：这条用例本身不能依赖 JVM 时区，否则换到 UTC 就变了
        LocalDateTime cutoff = LocalDateTime.of(2026, 6, 1, 0, 0, 0, 500_000_000);
        ledgerAt("product-1", "IN", 100, 100, "before-3s", cutoff.minusSeconds(3));
        ledgerAt("product-1", "IN", 10, 110, "before-1ms", cutoff.minusNanos(1_000_000));
        ledgerAt("product-1", "IN", 10, 120, "at-cutoff", cutoff);
        ledgerAt("product-1", "IN", 10, 130, "after-3s", cutoff.plusSeconds(3));

        int deleted = archiver(100, 10).archiveOnce(cutoff);

        assertEquals(2, deleted, "只有真的早于 cutoff 的两行该删");
        assertEquals(2, countOf("product-1"), "at-cutoff 留在窗口内、after-3s 是末笔");
        assertEquals(1, countOfRef("at-cutoff"), "正好等于 cutoff 不算窗口外");
        assertEquals(1, countOfRef("after-3s"));
        assertEquals(0, countOfRef("before-3s"));
        assertEquals(0, countOfRef("before-1ms"));
    }

    private long idOfRef(String refNo) {
        Long id = jdbcTemplate.queryForObject("SELECT id FROM stock_ledger WHERE ref_no = ?", Long.class, refNo);
        return id == null ? -1L : id;
    }

    private static StockReconcileReport reportWithBrokenLink(long id) {
        return new StockReconcileReport(ZonedDateTime.now(), 20, List.of(),
                List.of(new StockReconcileReport.BrokenLink("product-1", id, -10, 95, 105, -20)),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), 1);
    }

    private void ledger(String commodity, String kind, int delta, int balanceAfter, String refNo, int daysAgo) {
        ledgerAt(commodity, kind, delta, balanceAfter, refNo, StockTimes.now().minusDays(daysAgo));
    }

    private void ledgerAt(String commodity, String kind, int delta, int balanceAfter, String refNo,
            LocalDateTime createdAt) {
        jdbcTemplate.update("INSERT INTO stock_ledger(commodity_code, kind, delta, balance_after, ref_no, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, ?)",
                commodity, kind, delta, balanceAfter, refNo, createdAt);
    }

    private void stock(String commodity, int count) {
        jdbcTemplate.update("INSERT INTO stock_tbl(commodity_code, count) VALUES (?, ?)", commodity, count);
    }

    private void deduct(String deductNo, String commodity, int count, int daysAgo) {
        jdbcTemplate.update("INSERT INTO stock_deduct(deduct_no, commodity_code, count, created_at) "
                        + "VALUES (?, ?, ?, ?)",
                deductNo, commodity, count, StockTimes.now().minusDays(daysAgo));
    }

    private int countOf(String commodity) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_ledger WHERE commodity_code = ?", Integer.class, commodity);
        return value == null ? -1 : value;
    }

    private int countOfRef(String refNo) {
        Integer value = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_ledger WHERE ref_no = ?", Integer.class, refNo);
        return value == null ? -1 : value;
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
        List<Path> candidates = List.of(Path.of(relativePath), Path.of("../../" + relativePath),
                Path.of("../../../" + relativePath));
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
