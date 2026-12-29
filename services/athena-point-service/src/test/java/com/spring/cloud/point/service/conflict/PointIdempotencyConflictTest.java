package com.spring.cloud.point.service.conflict;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.adjust.PointAdjustRepository;
import com.spring.cloud.point.service.adjust.PointAdjustService;
import com.spring.cloud.point.service.deduct.PointDeductRepository;
import com.spring.cloud.point.service.deduct.PointDeductService;
import com.spring.cloud.point.service.dto.PointAdjustRequest;
import com.spring.cloud.point.service.dto.PointDeductRequest;
import com.spring.cloud.point.service.lot.PointLotProperties;
import com.spring.cloud.point.service.lot.PointLotRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 冲突明细的写入：最要紧的一条是「409 回滚之后明细还在」。
 *
 * <p>扣减走 {@code TransactionTemplate}、调账走方法级 {@code @Transactional}，两者都会因为 409 整体回滚；
 * 明细靠 {@code REQUIRES_NEW} 独立提交。把传播行为改回默认，这两条用例会红。</p>
 */
class PointIdempotencyConflictTest {

    private static final String ACCOUNT = "C-account";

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

    private PointAdjustService adjustService;

    private PointDeductService deductService;

    private PointConflictMetrics conflictMetrics;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        for (String table : List.of("point_idempotency_conflict", "point_adjust", "point_flow", "point_tbl",
                "point_lot")) {
            jdbcTemplate.update("DELETE FROM " + table);
        }

        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        conflictMetrics = new PointConflictMetrics(new SimpleMeterRegistry());
        PointIdempotencyConflictRecorder recorder =
                new PointIdempotencyConflictRecorder(new PointIdempotencyConflictRepository(jdbcTemplate),
                        transactionManager, conflictMetrics);
        PointLotRepository lotRepository = new PointLotRepository(jdbcTemplate);
        PointLotProperties properties = new PointLotProperties();
        properties.setTtl(java.time.Duration.ofDays(365));
        adjustService = new PointAdjustService(new PointAdjustRepository(jdbcTemplate), lotRepository, properties,
                transactionManager, recorder, new SimpleMeterRegistry());
        deductService = new PointDeductService(new PointDeductRepository(jdbcTemplate), lotRepository,
                transactionManager, recorder, new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("扣减换了数量：409 之后明细仍在，方向是「库里 30、本次 40」")
    void recordsDeductConflictAfterRollback() {
        credit(ACCOUNT, "seed-deduct", 100);
        deductService.deduct(new PointDeductRequest("D-1", ACCOUNT, 30, null));

        ApiException error = assertThrows(ApiException.class,
                () -> deductService.deduct(new PointDeductRequest("D-1", ACCOUNT, 40, null)));
        assertEquals(HttpStatus.CONFLICT, error.getStatus());

        List<Map<String, Object>> rows = conflicts();
        assertEquals(1, rows.size());
        Map<String, Object> row = rows.get(0);
        assertEquals("DEDUCT", row.get("kind"));
        assertEquals("D-1", row.get("biz_key"));
        assertEquals(ACCOUNT, row.get("expected_code"));
        assertEquals(30, ((Number) row.get("expected_count")).intValue());
        assertEquals(ACCOUNT, row.get("actual_code"));
        assertEquals(40, ((Number) row.get("actual_count")).intValue());
    }

    @Test
    @DisplayName("调账换了金额：409 之后明细仍在")
    void recordsAdjustConflictAfterRollback() {
        adjustService.adjust(new PointAdjustRequest("A-1", ACCOUNT, 20, PointAdjustService.MODE_COMPENSATE, "对账差异", "rock"));

        ApiException error = assertThrows(ApiException.class, () -> adjustService.adjust(
                new PointAdjustRequest("A-1", ACCOUNT, 21, PointAdjustService.MODE_COMPENSATE, "对账差异", "rock")));
        assertEquals(HttpStatus.CONFLICT, error.getStatus());

        List<Map<String, Object>> rows = conflicts();
        assertEquals(1, rows.size());
        assertEquals("ADJUST", rows.get(0).get("kind"));
        assertEquals(20, ((Number) rows.get(0).get("expected_count")).intValue());
        assertEquals(21, ((Number) rows.get(0).get("actual_count")).intValue());
    }

    @Test
    @DisplayName("同参重放是正常重试，不写明细")
    void duplicateWritesNothing() {
        credit(ACCOUNT, "seed-dup", 100);
        deductService.deduct(new PointDeductRequest("D-2", ACCOUNT, 10, null));
        deductService.deduct(new PointDeductRequest("D-2", ACCOUNT, 10, null));
        adjustService.adjust(new PointAdjustRequest("A-2", ACCOUNT, 5, PointAdjustService.MODE_COMPENSATE, "r", "rock"));
        adjustService.adjust(new PointAdjustRequest("A-2", ACCOUNT, 5, PointAdjustService.MODE_COMPENSATE, "r", "rock"));

        assertEquals(0, conflicts().size());
    }

    @Test
    @DisplayName("冲突写入成功后 athena.point.conflict{kind} 跟着涨")
    void countsConflictMetric() {
        credit(ACCOUNT, "seed-metric", 100);
        deductService.deduct(new PointDeductRequest("D-M1", ACCOUNT, 10, null));
        assertThrows(ApiException.class, () -> deductService.deduct(new PointDeductRequest("D-M1", ACCOUNT, 20, null)));

        assertEquals(1.0, conflictMetrics.recordedCount("DEDUCT"));
        assertEquals(0.0, conflictMetrics.recordedCount("ADJUST"), "别的路径不该被算进来");
        assertEquals(0.0, conflictMetrics.failedCount());
    }

    @Test
    @DisplayName("明细表没了：写失败计数 +1，业务仍按 409 返回而不是 500")
    void countsFailedMetricWhenDetailCannotBeWritten() {
        credit(ACCOUNT, "seed-metric-fail", 100);
        deductService.deduct(new PointDeductRequest("D-M2", ACCOUNT, 10, null));
        jdbcTemplate.execute("DROP TABLE point_idempotency_conflict");
        try {
            ApiException error = assertThrows(ApiException.class,
                    () -> deductService.deduct(new PointDeductRequest("D-M2", ACCOUNT, 20, null)));

            assertEquals(HttpStatus.CONFLICT, error.getStatus());
            assertEquals(1.0, conflictMetrics.failedCount());
            assertEquals(0.0, conflictMetrics.recordedCount("DEDUCT"), "失败不计成功");
        } finally {
            initSchema();
        }
    }

    @Test
    @DisplayName("同一把钥匙撞两次就记两行：明细记的是次数，不是去重")
    void recordsEveryConflict() {
        credit(ACCOUNT, "seed-twice", 100);
        deductService.deduct(new PointDeductRequest("D-3", ACCOUNT, 10, null));
        assertThrows(ApiException.class, () -> deductService.deduct(new PointDeductRequest("D-3", ACCOUNT, 20, null)));
        assertThrows(ApiException.class, () -> deductService.deduct(new PointDeductRequest("D-3", ACCOUNT, 30, null)));

        List<Map<String, Object>> rows = conflicts();
        assertEquals(2, rows.size());
        assertEquals(20, ((Number) rows.get(1).get("actual_count")).intValue(), "倒序前一条是较早那次");
        assertEquals(30, ((Number) rows.get(0).get("actual_count")).intValue());
    }

    private List<Map<String, Object>> conflicts() {
        return jdbcTemplate.queryForList("""
                SELECT kind, biz_key, expected_code, expected_count, actual_code, actual_count
                FROM point_idempotency_conflict ORDER BY id DESC""");
    }

    private void credit(String pointCode, String messageId, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES (?, ?, ?, NULL, NOW(3))""", messageId, pointCode, count);
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, NULL, NOW(3))""", pointCode, messageId, count, count);
        jdbcTemplate.update("""
                INSERT INTO point_tbl(point_code, count) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE count = count + ?""", pointCode, count, count);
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
