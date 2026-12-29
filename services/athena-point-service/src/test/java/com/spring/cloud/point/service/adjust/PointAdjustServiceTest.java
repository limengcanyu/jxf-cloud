package com.spring.cloud.point.service.adjust;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.conflict.PointConflictMetrics;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRecorder;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRepository;
import com.spring.cloud.point.service.dto.PointAdjustRequest;
import com.spring.cloud.point.service.lot.PointLotProperties;
import com.spring.cloud.point.service.lot.PointLotRepository;
import com.spring.cloud.point.service.dto.PointAdjustResult;
import com.spring.cloud.point.service.reconcile.PointReconcileRepository;
import com.spring.cloud.point.service.reconcile.PointReconciler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 MySQL 上的调账：余额、审计、流水三者必须同进同退，同号重复只能生效一次。
 */
class PointAdjustServiceTest {

    private static final String ACCOUNT = "U-adjust";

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

    private PointAdjustRepository adjustRepository;

    private PointIdempotencyConflictRecorder conflictRecorder;

    private PointAdjustService service;

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_adjust");
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        jdbcTemplate.update("DELETE FROM point_lot");

        registry = new SimpleMeterRegistry();
        adjustRepository = new PointAdjustRepository(jdbcTemplate);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        conflictRecorder = new PointIdempotencyConflictRecorder(
                new PointIdempotencyConflictRepository(jdbcTemplate), transactionManager,
                new PointConflictMetrics(new SimpleMeterRegistry()));
        service = new PointAdjustService(adjustRepository, new PointLotRepository(jdbcTemplate),
                lotProperties(), transactionManager, conflictRecorder, registry);
    }

    private PointLotProperties lotProperties() {
        PointLotProperties properties = new PointLotProperties();
        properties.setTtl(java.time.Duration.ofDays(365));
        return properties;
    }

    @Test
    @DisplayName("加分为不存在的账户建行，并同时写审计与流水")
    void appliesAddOnNewAccount() {
        PointAdjustResult result = service.adjust(request("A-1", 50));

        assertTrue(result.applied());
        assertEquals(0, result.balanceBefore());
        assertEquals(50, result.balanceAfter());
        assertEquals(50, balance());
        assertEquals(1, adjustRepository.countAdjust("A-1"));
        assertEquals(50, flowSum());
        assertEquals(1, counter("applied"));
    }

    @Test
    @DisplayName("扣减生效，余额与流水同时减少")
    void deductsPoints() {
        credit("order-created:1", 100);

        PointAdjustResult result = service.adjust(request("A-2", -30));

        assertTrue(result.applied());
        assertEquals(100, result.balanceBefore());
        assertEquals(70, result.balanceAfter());
        assertEquals(70, balance());
        assertEquals(70, flowSum(), "调账流水必须补上，否则对账不恢复");
    }

    @Test
    @DisplayName("扣成负数直接 409，且不留下任何痕迹")
    void rejectsOverdraft() {
        credit("order-created:1", 10);

        ApiException e = assertThrows(ApiException.class, () -> service.adjust(request("A-3", -11)));

        assertEquals(HttpStatus.CONFLICT, e.getStatus());
        assertEquals(10, balance());
        assertEquals(0, adjustRepository.countAdjust("A-3"));
        assertEquals(1, counter("rejected"));
    }

    @Test
    @DisplayName("同号重试返回首次结果，余额只变一次")
    void duplicateAdjustNoIsIdempotent() {
        PointAdjustResult first = service.adjust(request("A-4", 20));
        PointAdjustResult second = service.adjust(request("A-4", 20));

        assertTrue(first.applied());
        assertFalse(second.applied());
        assertEquals(first.balanceAfter(), second.balanceAfter());
        assertEquals(20, balance());
        assertEquals(1, adjustRepository.countAdjust("A-4"));
        assertEquals(20, flowSum());
        assertEquals(1, counter("duplicate"));
    }

    @Test
    @DisplayName("同一个 adjustNo 换了账户、金额或模式：409，数据一个字节都不改")
    void rejectsReusedAdjustNo() {
        assertTrue(service.adjust(request("A-9", 20)).applied());

        List<PointAdjustRequest> reused = List.of(
                new PointAdjustRequest("A-9", "U-other", 20, PointAdjustService.MODE_COMPENSATE, "对账差异调整", "rock"),
                request("A-9", 21),
                new PointAdjustRequest("A-9", ACCOUNT, null, PointAdjustService.MODE_REPAIR, "对账差异修复", "rock"));
        for (PointAdjustRequest request : reused) {
            ApiException error = assertThrows(ApiException.class, () -> service.adjust(request));
            assertEquals(HttpStatus.CONFLICT, error.getStatus());
            assertTrue(error.getMessage().contains("同一个 adjustNo"), error.getMessage());
        }

        assertEquals(20, balance());
        assertEquals(0, balanceOf("U-other"), "换了账户的那次不能给新账户建行");
        assertEquals(1, adjustRepository.countAdjust("A-9"));
        assertEquals(20, flowSum());
        assertEquals(3, counter("reused"));
        assertEquals(0, counter("duplicate"));
    }

    @Test
    @DisplayName("老行没记 mode：只比账户，金额变了也仍按幂等重放")
    void legacyRowWithoutModeOnlyComparesAccount() {
        assertTrue(service.adjust(request("A-8", 20)).applied());
        jdbcTemplate.update("UPDATE point_adjust SET mode = NULL WHERE adjust_no = 'A-8'");

        PointAdjustResult replay = service.adjust(request("A-8", 21));

        assertFalse(replay.applied());
        assertEquals(20, replay.count(), "回放的是首次那笔，不是这次申请的 21");
        assertEquals(20, balance());
        assertEquals(1, adjustRepository.countAdjust("A-8"));
        assertEquals(1, counter("duplicate"));
        assertEquals(0, counter("reused"));
    }

    @Test
    @DisplayName("审计行记下 mode：补偿写 COMPENSATE，修复写 REPAIR")
    void recordsModeInAudit() {
        credit("order-created:1", 50);
        service.adjust(request("A-6", 10));
        assertEquals("COMPENSATE", mode("A-6"));

        jdbcTemplate.update("UPDATE point_tbl SET count = 45 WHERE point_code = ?", ACCOUNT);
        service.adjust(repair("A-7"));
        assertEquals("REPAIR", mode("A-7"));
    }

    @Test
    @DisplayName("并发同号只生效一次，另一个拿到已提交结果")
    void concurrentSameAdjustNoAppliesOnce() throws Exception {
        credit("order-created:1", 10);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<PointAdjustResult>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Callable<PointAdjustResult> call = () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return service.adjust(request("A-5", 5));
                };
                futures.add(pool.submit(call));
            }
            List<PointAdjustResult> results = new ArrayList<>();
            for (Future<PointAdjustResult> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            long appliedCount = results.stream().filter(PointAdjustResult::applied).count();
            assertEquals(1, appliedCount, "并发同号只能有一次真正生效");
            assertEquals(15, balance(), "余额只加一次");
            assertEquals(1, adjustRepository.countAdjust("A-5"));
            assertEquals(15, flowSum());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("参数校验在 service 层，全部 400")
    void validatesRequest() {
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(new PointAdjustRequest(
                        "A-6", ACCOUNT, 0, "COMPENSATE", "r", "rock"))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(new PointAdjustRequest(
                        "A-7", ACCOUNT, 1_000_001, "COMPENSATE", "r", "rock"))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(new PointAdjustRequest(
                        "A-8", ACCOUNT, 1, "COMPENSATE", " ", "rock"))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(new PointAdjustRequest(
                        "x".repeat(65), ACCOUNT, 1, "COMPENSATE", "r", "rock"))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(new PointAdjustRequest(
                        "A-9", ACCOUNT, 1, "COMPENSATE", "r", null))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(new PointAdjustRequest(
                        "A-11", ACCOUNT, 1, "REPAIR", "r", "rock"))).getStatus(), "REPAIR 不接受 count");
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.adjust(new PointAdjustRequest(
                        "A-12", ACCOUNT, 1, "MERGE", "r", "rock"))).getStatus(), "未知 mode");
        assertEquals(0, balance(), "校验失败不应改任何数据");
    }

    @Test
    @DisplayName("补偿型调账不改变既有差额——这正是 REPAIR 存在的理由")
    void compensateKeepsExistingDiff() {
        credit("order-created:1", 100);
        // 模拟有人手工把余额改大 7，此时账不平
        jdbcTemplate.update("UPDATE point_tbl SET count = 107 WHERE point_code = ?", ACCOUNT);
        PointReconciler reconciler = new PointReconciler(new PointReconcileRepository(jdbcTemplate), registry, 20);
        // 手工改大余额：余额对流水、余额对批次两条检查都会命中同一个差额
        assertEquals(2, reconciler.reconcileOnce().total());

        service.adjust(request("A-9b", -7));

        assertEquals(100, balance());
        assertEquals(93, flowSum());
        assertEquals(2, reconciler.reconcileOnce().total(), "两边同时动，差额不变，两条检查都还差 7");
    }

    @Test
    @DisplayName("REPAIR 以流水为准修好差异，对账回到 0")
    void repairSettlesReconcile() {
        credit("order-created:1", 100);
        jdbcTemplate.update("UPDATE point_tbl SET count = 107 WHERE point_code = ?", ACCOUNT);
        PointReconciler reconciler = new PointReconciler(new PointReconcileRepository(jdbcTemplate), registry, 20);
        assertEquals(2, reconciler.reconcileOnce().total());

        PointAdjustResult result = service.adjust(repair("A-10"));

        assertTrue(result.applied());
        assertEquals(107, result.balanceBefore());
        assertEquals(100, result.balanceAfter());
        assertEquals(-7, result.count());
        assertEquals(0, reconciler.reconcileOnce().total());
        assertEquals(100, balance());
        assertEquals(100, flowSum(), "修复不写流水");
    }

    @Test
    @DisplayName("REPAIR 能修孤儿流水：账户行不存在时按流水合计建行")
    void repairCreatesMissingAccount() {
        credit("order-created:1", 30);
        jdbcTemplate.update("DELETE FROM point_tbl WHERE point_code = ?", ACCOUNT);
        PointReconciler reconciler = new PointReconciler(new PointReconcileRepository(jdbcTemplate), registry, 20);
        assertEquals(1, reconciler.reconcileOnce().total(), "孤儿流水");

        PointAdjustResult result = service.adjust(repair("A-13"));

        assertTrue(result.applied());
        assertEquals(0, result.balanceBefore());
        assertEquals(30, result.balanceAfter());
        assertEquals(30, balance());
        assertEquals(0, reconciler.reconcileOnce().total());
    }

    @Test
    @DisplayName("REPAIR 在账已平时是 noop，不写审计")
    void repairWhenBalancedIsNoop() {
        credit("order-created:1", 10);

        PointAdjustResult result = service.adjust(repair("A-14"));

        assertFalse(result.applied());
        assertEquals(10, result.balanceAfter());
        assertEquals(0, adjustRepository.countAdjust("A-14"));
        assertEquals(1, counter("noop"));
    }

    private PointAdjustRequest request(String adjustNo, int count) {
        return new PointAdjustRequest(adjustNo, ACCOUNT, count, PointAdjustService.MODE_COMPENSATE,
                "对账差异调整", "rock");
    }

    private PointAdjustRequest repair(String adjustNo) {
        return new PointAdjustRequest(adjustNo, ACCOUNT, null, PointAdjustService.MODE_REPAIR,
                "对账差异修复", "rock");
    }

    private void credit(String messageId, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES (?, ?, ?, NULL, NOW(3))""", messageId, ACCOUNT, count);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, NULL, NOW(3))""", ACCOUNT, messageId, count, count);
        jdbcTemplate.update("""
                INSERT INTO point_tbl(point_code, count) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE count = count + ?""", ACCOUNT, count, count);
    }

    private int balance() {
        List<Integer> rows = jdbcTemplate.queryForList(
                "SELECT count FROM point_tbl WHERE point_code = ?", Integer.class, ACCOUNT);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    private int balanceOf(String pointCode) {
        List<Integer> rows = jdbcTemplate.queryForList(
                "SELECT count FROM point_tbl WHERE point_code = ?", Integer.class, pointCode);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    private String mode(String adjustNo) {
        return jdbcTemplate.queryForObject(
                "SELECT mode FROM point_adjust WHERE adjust_no = ?", String.class, adjustNo);
    }

    private int flowSum() {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(count), 0) FROM point_flow WHERE point_code = ?", Integer.class, ACCOUNT);
        return total == null ? 0 : total;
    }

    private double counter(String result) {
        Counter counter = registry.find(PointAdjustService.ADJUST_METRIC).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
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
