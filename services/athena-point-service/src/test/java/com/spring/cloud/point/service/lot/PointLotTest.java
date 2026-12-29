package com.spring.cloud.point.service.lot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批次模型本身：建批的到期时间、流水与批次一一对应、先到期先扣的顺序。
 *
 * <p>真实 MySQL，因为要验的是 {@code ORDER BY expire_at IS NULL, expire_at, id} 在数据库里的排序行为。
 */
class PointLotTest {

    private static final String ACCOUNT = "U-lot";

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

    private PointLotRepository repository;

    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_lot");
        jdbcTemplate.update("DELETE FROM point_tbl");
        repository = new PointLotRepository(jdbcTemplate);
        transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Test
    @DisplayName("入账建批：剩余等于总量，到期时间是入账时间加上 ttl")
    void createsLotWithTtl() {
        repository.insertCreditLot(ACCOUNT, "order-created:1", 100, Duration.ofDays(30));

        LocalDateTime expireAt = jdbcTemplate.queryForObject(
                "SELECT expire_at FROM point_lot WHERE message_id = 'order-created:1'", LocalDateTime.class);
        assertNotNull(expireAt);
        long days = Duration.between(LocalDateTime.now(), expireAt).toDays();
        assertTrue(days >= 29 && days <= 30, "到期时间应约为 30 天后，实际 " + days + " 天");
        assertEquals(100, repository.lotTotal(ACCOUNT));
    }

    @Test
    @DisplayName("ttl 为 0 或负数表示永不过期")
    void nonPositiveTtlMeansPermanent() {
        repository.insertCreditLot(ACCOUNT, "order-created:2", 10, Duration.ZERO);
        repository.insertCreditLot(ACCOUNT, "order-created:3", 20, Duration.ofDays(-1));

        assertNull(jdbcTemplate.queryForObject(
                "SELECT expire_at FROM point_lot WHERE message_id = 'order-created:2'", LocalDateTime.class));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT expire_at FROM point_lot WHERE message_id = 'order-created:3'", LocalDateTime.class));
        assertEquals(30, repository.lotTotal(ACCOUNT));
    }

    @Test
    @DisplayName("同一笔入账只建一个批次，重复建批撞唯一键")
    void rejectsDuplicateMessage() {
        repository.insertCreditLot(ACCOUNT, "order-created:4", 50, Duration.ofDays(365));

        assertThrows(DuplicateKeyException.class,
                () -> repository.insertCreditLot(ACCOUNT, "order-created:4", 50, Duration.ofDays(365)));
        assertEquals(1, repository.countLots(ACCOUNT));
    }

    @Test
    @DisplayName("先到期先扣：最早到期的批次先被消耗")
    void consumesEarliestExpiryFirst() {
        repository.insertCreditLot(ACCOUNT, "lot-late", 100, Duration.ofDays(300));
        repository.insertCreditLot(ACCOUNT, "lot-early", 100, Duration.ofDays(30));
        Long earlyId = idOf("lot-early");
        Long lateId = idOf("lot-late");

        int consumed = transactionTemplate.execute(status -> repository.consumeFifo(ACCOUNT, 150));

        assertEquals(150, consumed);
        assertEquals(0, repository.remaining(earlyId));
        assertEquals(50, repository.remaining(lateId));
        assertEquals(50, repository.lotTotal(ACCOUNT));
    }

    @Test
    @DisplayName("永不过期的批次排在最后，只有其他批次扣光才动")
    void consumesPermanentLotLast() {
        repository.insertCreditLot(ACCOUNT, "lot-permanent", 100, Duration.ZERO);
        repository.insertCreditLot(ACCOUNT, "lot-expiring", 100, Duration.ofDays(30));
        Long permanentId = idOf("lot-permanent");
        Long expiringId = idOf("lot-expiring");

        transactionTemplate.execute(status -> repository.consumeFifo(ACCOUNT, 100));
        assertEquals(0, repository.remaining(expiringId));
        assertEquals(100, repository.remaining(permanentId));

        transactionTemplate.execute(status -> repository.consumeFifo(ACCOUNT, 40));
        assertEquals(60, repository.remaining(permanentId));
    }

    @Test
    @DisplayName("跨批扣减：扣量大于最早一批时继续消耗下一批")
    void spansMultipleLots() {
        repository.insertCreditLot(ACCOUNT, "lot-1", 30, Duration.ofDays(10));
        repository.insertCreditLot(ACCOUNT, "lot-2", 30, Duration.ofDays(20));
        repository.insertCreditLot(ACCOUNT, "lot-3", 30, Duration.ofDays(30));

        int consumed = transactionTemplate.execute(status -> repository.consumeFifo(ACCOUNT, 70));

        assertEquals(70, consumed);
        assertEquals(0, repository.remaining(idOf("lot-1")));
        assertEquals(0, repository.remaining(idOf("lot-2")));
        assertEquals(20, repository.remaining(idOf("lot-3")));
    }

    @Test
    @DisplayName("批次不够时返回实际消耗量，不抛异常（余额够不够由账户表裁决）")
    void returnsConsumedWhenLotsInsufficient() {
        repository.insertCreditLot(ACCOUNT, "lot-solo", 20, Duration.ofDays(10));

        int consumed = transactionTemplate.execute(status -> repository.consumeFifo(ACCOUNT, 50));

        assertEquals(20, consumed);
        assertEquals(0, repository.lotTotal(ACCOUNT));
    }

    @Test
    @DisplayName("永久批次可以手工补入，用于存量回填与 REPAIR")
    void insertsPermanentLot() {
        repository.insertPermanentLot(ACCOUNT, "point-backfill:" + ACCOUNT, 88);

        assertNull(jdbcTemplate.queryForObject(
                "SELECT expire_at FROM point_lot WHERE message_id = ?", LocalDateTime.class,
                "point-backfill:" + ACCOUNT));
        assertEquals(88, repository.lotTotal(ACCOUNT));
    }

    private Long idOf(String messageId) {
        return jdbcTemplate.queryForObject("SELECT id FROM point_lot WHERE message_id = ?", Long.class, messageId);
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
