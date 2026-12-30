package com.spring.cloud.point.service.deduct;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.dto.PointDeductRequest;
import com.spring.cloud.point.service.dto.PointDeductResult;
import com.spring.cloud.point.service.conflict.PointConflictMetrics;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRecorder;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRepository;
import com.spring.cloud.point.service.lot.PointLotRepository;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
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
 * 真实 MySQL 上的扣减：不能扣成负数，同号只能扣一次，扣完账要平。
 */
class PointDeductServiceTest {

    private static final String ACCOUNT = "U-deduct";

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

    private PointDeductService service;

    private SimpleMeterRegistry registry;

    private PointIdempotencyConflictRecorder conflictRecorder;

    @BeforeEach
    void setUp() {
        dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_adjust");
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        jdbcTemplate.update("DELETE FROM point_lot");

        registry = new SimpleMeterRegistry();
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        conflictRecorder = new PointIdempotencyConflictRecorder(
                new PointIdempotencyConflictRepository(jdbcTemplate), transactionManager,
                new PointConflictMetrics(new SimpleMeterRegistry()));
        service = new PointDeductService(new PointDeductRepository(jdbcTemplate),
                new PointLotRepository(jdbcTemplate), transactionManager, conflictRecorder, registry);
    }

    @Test
    @DisplayName("扣减写负数流水，余额与流水同步减少")
    void deductsAndWritesNegativeFlow() {
        credit(100);

        PointDeductResult result = service.deduct(request("D-1", 30));

        assertTrue(result.applied());
        assertEquals(70, result.balanceAfter());
        assertEquals(70, balance());
        assertEquals(70, flowSum());
        Integer stored = jdbcTemplate.queryForObject(
                "SELECT count FROM point_flow WHERE message_id = 'point-deduct:D-1'", Integer.class);
        assertEquals(-30, stored);
        assertEquals(1, counter("applied"));
    }

    @Test
    @DisplayName("余额恰好扣光")
    void deductsExactlyToZero() {
        credit(50);

        PointDeductResult result = service.deduct(request("D-2", 50));

        assertTrue(result.applied());
        assertEquals(0, result.balanceAfter());
        assertEquals(0, balance());
        assertEquals(0, flowSum());
    }

    @Test
    @DisplayName("余额不足 409，余额与流水都不动")
    void rejectsInsufficientWithoutTrace() {
        credit(10);

        ApiException e = assertThrows(ApiException.class, () -> service.deduct(request("D-3", 11)));

        assertEquals(HttpStatus.CONFLICT, e.getStatus());
        assertTrue(e.getMessage().contains("10"), "错误信息要带当前余额：" + e.getMessage());
        assertEquals(10, balance());
        assertEquals(10, flowSum());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_flow WHERE message_id = 'point-deduct:D-3'", Integer.class));
        assertEquals(1, counter("insufficient"));
    }

    @Test
    @DisplayName("同号重试只扣一次")
    void duplicateOnlyOnce() {
        credit(100);

        PointDeductResult first = service.deduct(request("D-4", 20));
        PointDeductResult second = service.deduct(request("D-4", 20));

        assertTrue(first.applied());
        assertFalse(second.applied());
        assertEquals(20, second.count());
        assertEquals(80, balance());
        assertEquals(80, flowSum());
        assertEquals(1, counter("duplicate"));
    }

    @Test
    @DisplayName("同一个 deductNo 换了账户或数量：409、记 reused、余额与流水都不动")
    void rejectsReusedDeductNo() {
        credit(100);
        assertTrue(service.deduct(request("D-5", 20)).applied());

        for (PointDeductRequest req : List.of(
                new PointDeductRequest("D-5", "U-other", 20, null),
                request("D-5", 21))) {
            ApiException e = assertThrows(ApiException.class, () -> service.deduct(req),
                    "换了参数就不该当作「之前扣过了」：" + req);
            assertEquals(HttpStatus.CONFLICT, e.getStatus());
            assertTrue(e.getMessage().contains("同一个 deductNo"), e.getMessage());
        }

        assertEquals(80, balance());
        assertEquals(80, flowSum());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_flow WHERE message_id = 'point-deduct:D-5'", Integer.class));
        assertEquals(0, balanceOf("U-other"));
        assertEquals(2, counter("reused"));
        assertEquals(0, counter("duplicate"), "键复用是拒绝，不能混进「幂等命中」");
        assertEquals(1, counter("applied"));
    }

    @Test
    @DisplayName("并发同号只扣一次")
    void concurrentSameDeductNo() throws Exception {
        credit(100);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<PointDeductResult>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return service.deduct(request("D-5", 20));
                }));
            }
            long applied = 0;
            for (Future<PointDeductResult> future : futures) {
                if (future.get(30, TimeUnit.SECONDS).applied()) {
                    applied++;
                }
            }
            assertEquals(1, applied);
            assertEquals(80, balance());
            assertEquals(80, flowSum());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("并发两笔不同号不会扣成负数")
    void concurrentDifferentDeductNoNeverNegative() throws Exception {
        credit(10);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                String deductNo = "D-6-" + i;
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        service.deduct(request(deductNo, 10));
                        return true;
                    } catch (ApiException e) {
                        return false;
                    }
                }));
            }
            int succeeded = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(30, TimeUnit.SECONDS)) {
                    succeeded++;
                }
            }
            assertEquals(1, succeeded, "余额只够一笔");
            assertEquals(0, balance(), "余额不能为负");
            assertEquals(0, flowSum());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("参数校验在 service 层")
    void validatesRequest() {
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.deduct(null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.deduct(new PointDeductRequest(
                        "D-7", ACCOUNT, 0, null))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.deduct(new PointDeductRequest(
                        "D-8", ACCOUNT, -5, null))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.deduct(new PointDeductRequest(
                        "D-9", ACCOUNT, 1_000_001, null))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.deduct(new PointDeductRequest(
                        " ", ACCOUNT, 1, null))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.deduct(new PointDeductRequest(
                        "x".repeat(65), ACCOUNT, 1, null))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.deduct(new PointDeductRequest(
                        "D-10", null, 1, null))).getStatus());
        assertEquals(7, counter("rejected"), "七个校验失败都记 rejected");
    }

    @Test
    @DisplayName("扣减之后账仍然平")
    void deductKeepsReconcileClean() {
        credit(100);
        service.deduct(request("D-11", 40));

        PointReconciler reconciler = new PointReconciler(new PointReconcileRepository(jdbcTemplate), registry, 20);

        assertEquals(0, reconciler.reconcileOnce().total());
        assertEquals(60, balance());
        assertEquals(60, flowSum());
    }

    private PointDeductRequest request(String deductNo, int count) {
        return new PointDeductRequest(deductNo, ACCOUNT, count, null);
    }

    @Test
    @DisplayName("撞上死锁回滚后重试一次，仍然只扣一次")
    void deadlockRetriedOnce() {
        credit(100);
        DeadlockRepository repository = new DeadlockRepository(1);
        PointDeductService retrying = serviceWith(repository);

        PointDeductResult result = retrying.deduct(request("D-9", 20));

        assertTrue(result.applied(), "重试后应当扣成功");
        assertEquals(2, repository.calls(), "首次死锁 + 重试一次");
        assertEquals(80, balance());
        assertEquals(80, flowSum());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_flow WHERE message_id = 'point-deduct:D-9'", Integer.class),
                "重试不能写出第二条流水");
    }

    @Test
    @DisplayName("两次都死锁就把异常抛出去，余额与流水都不动")
    void deadlockTwicePropagates() {
        credit(100);
        DeadlockRepository repository = new DeadlockRepository(2);
        PointDeductService alwaysBlocked = serviceWith(repository);

        assertThrows(PessimisticLockingFailureException.class,
                () -> alwaysBlocked.deduct(request("D-10", 20)));

        assertEquals(2, repository.calls(), "只重试一次，不该无限重试");
        assertEquals(100, balance(), "回滚后余额不能变");
        assertEquals(100, flowSum(), "回滚后不能留下流水");
    }

    private PointDeductService serviceWith(PointDeductRepository repository) {
        return new PointDeductService(repository, new PointLotRepository(jdbcTemplate),
                new DataSourceTransactionManager(dataSource), conflictRecorder, registry);
    }

    /**
     * 前 {@code failTimes} 次 {@code insertFlow} 抛死锁，之后走真实实现。
     *
     * <p>不靠概率复现：并发同号的死锁单类单跑 6 遍、SQL 级 20 轮并发同名插入都没复现
     * （见 docs/design/deduct-deadlock-retry.md），所以用次数注入来验「重试」这件事本身。
     */
    private final class DeadlockRepository extends PointDeductRepository {

        private final int failTimes;

        private int calls;

        DeadlockRepository(int failTimes) {
            super(jdbcTemplate);
            this.failTimes = failTimes;
        }

        @Override
        public boolean insertFlow(String deductNo, String pointCode, int count, Integer orderId) {
            if (++calls <= failTimes) {
                throw new CannotAcquireLockException(
                        "Deadlock found when trying to get lock; try restarting transaction");
            }
            return super.insertFlow(deductNo, pointCode, count, orderId);
        }

        int calls() {
            return calls;
        }
    }

    private void credit(int count) {
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES ('order-created:seed', ?, ?, NULL, NOW(3))""", ACCOUNT, count);
        // 按真实入账路径同时建批，否则对账的「余额对批次」会多报一条
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, 'order-created:seed', ?, ?, NULL, NOW(3))""", ACCOUNT, count, count);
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

    private int flowSum() {
        Integer total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(count), 0) FROM point_flow WHERE point_code = ?", Integer.class, ACCOUNT);
        return total == null ? 0 : total;
    }

    private double counter(String result) {
        Counter counter = registry.find(PointDeductService.DEDUCT_METRIC).tag("result", result).counter();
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
