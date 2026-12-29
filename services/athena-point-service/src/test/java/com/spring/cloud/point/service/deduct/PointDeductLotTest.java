package com.spring.cloud.point.service.deduct;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.dto.PointDeductRequest;
import com.spring.cloud.point.service.dto.PointDeductResult;
import com.spring.cloud.point.service.conflict.PointConflictMetrics;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRecorder;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRepository;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 扣减与批次联动：扣减必须按到期时间消耗批次，且「余额 = 批次剩余合计」在成功扣减后仍然成立。
 */
class PointDeductLotTest {

    private static final String ACCOUNT = "U-deduct-lot";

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

    private PointLotRepository lotRepository;

    private PointDeductService service;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_lot");
        jdbcTemplate.update("DELETE FROM point_flow");
        jdbcTemplate.update("DELETE FROM point_tbl");
        lotRepository = new PointLotRepository(jdbcTemplate);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        service = new PointDeductService(new PointDeductRepository(jdbcTemplate), lotRepository,
                transactionManager,
                new PointIdempotencyConflictRecorder(new PointIdempotencyConflictRepository(jdbcTemplate),
                        transactionManager, new PointConflictMetrics(new SimpleMeterRegistry())),
                new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("扣减先消耗最早到期的批次")
    void deductsFromEarliestLot() {
        seedLot("lot-early", 20, 10);
        seedLot("lot-late", 100, 300);
        seedBalance(120);

        PointDeductResult result = service.deduct(request("L-1", 30));

        assertTrue(result.applied());
        assertEquals(90, result.balanceAfter());
        assertEquals(0, lotRepository.remaining(idOf("lot-early")));
        assertEquals(90, lotRepository.remaining(idOf("lot-late")));
        assertEquals(90, lotRepository.lotTotal(ACCOUNT), "批次合计应等于余额");
    }

    @Test
    @DisplayName("扣量跨批时继续消耗下一批")
    void deductsAcrossLots() {
        seedLot("lot-1", 30, 10);
        seedLot("lot-2", 30, 20);
        seedLot("lot-3", 30, 30);
        seedBalance(90);

        service.deduct(request("L-2", 50));

        assertEquals(0, lotRepository.remaining(idOf("lot-1")));
        assertEquals(10, lotRepository.remaining(idOf("lot-2")));
        assertEquals(30, lotRepository.remaining(idOf("lot-3")));
        assertEquals(40, lotRepository.lotTotal(ACCOUNT));
    }

    @Test
    @DisplayName("永不过期的批次最后才扣")
    void keepsPermanentLotForLast() {
        seedPermanentLot("lot-permanent", 100);
        seedLot("lot-expiring", 100, 30);
        seedBalance(200);

        service.deduct(request("L-3", 150));

        assertEquals(0, lotRepository.remaining(idOf("lot-expiring")));
        assertEquals(50, lotRepository.remaining(idOf("lot-permanent")));
    }

    @Test
    @DisplayName("余额不足时 409，批次消耗随事务回滚")
    void rollsBackLotConsumptionWhenInsufficient() {
        seedLot("lot-only", 50, 30);
        seedBalance(50);

        ApiException error = assertThrows(ApiException.class, () -> service.deduct(request("L-4", 80)));

        assertEquals(HttpStatus.CONFLICT, error.getStatus());
        assertEquals(50, lotRepository.remaining(idOf("lot-only")), "扣减失败不能吃掉批次");
        assertEquals(50, lotRepository.lotTotal(ACCOUNT));
        assertEquals(50, balance());
    }

    @Test
    @DisplayName("扣光余额后批次合计为 0")
    void consumesAllLotsWhenDeductingEverything() {
        seedLot("lot-a", 40, 10);
        seedLot("lot-b", 60, 20);
        seedBalance(100);

        service.deduct(request("L-5", 100));

        assertEquals(0, lotRepository.lotTotal(ACCOUNT));
        assertEquals(0, balance());
    }

    private void seedLot(String messageId, int count, int expireInDays) {
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, DATE_ADD(NOW(3), INTERVAL ? DAY), NOW(3))""",
                ACCOUNT, messageId, count, count, expireInDays);
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES (?, ?, ?, NULL, NOW(3))""", messageId, ACCOUNT, count);
    }

    private void seedPermanentLot(String messageId, int count) {
        jdbcTemplate.update("""
                INSERT INTO point_lot(point_code, message_id, count, remaining, expire_at, created_at)
                VALUES (?, ?, ?, ?, NULL, NOW(3))""", ACCOUNT, messageId, count, count);
        jdbcTemplate.update("""
                INSERT INTO point_flow(message_id, point_code, count, order_id, created_at)
                VALUES (?, ?, ?, NULL, NOW(3))""", messageId, ACCOUNT, count);
    }

    private void seedBalance(int count) {
        jdbcTemplate.update("INSERT INTO point_tbl(point_code, count) VALUES (?, ?)", ACCOUNT, count);
    }

    private Long idOf(String messageId) {
        return jdbcTemplate.queryForObject("SELECT id FROM point_lot WHERE message_id = ?", Long.class, messageId);
    }

    private int balance() {
        return jdbcTemplate.queryForObject(
                "SELECT count FROM point_tbl WHERE point_code = ?", Integer.class, ACCOUNT);
    }

    private PointDeductRequest request(String deductNo, int count) {
        return new PointDeductRequest(deductNo, ACCOUNT, count, null);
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
