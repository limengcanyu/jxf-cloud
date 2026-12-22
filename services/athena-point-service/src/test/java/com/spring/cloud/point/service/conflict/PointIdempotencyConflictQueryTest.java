package com.spring.cloud.point.service.conflict;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.dto.PointIdempotencyConflictSummary;
import com.spring.cloud.point.service.dto.PointIdempotencyConflictView;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 冲突明细的查询：倒序、按 kind 过滤、键集翻页与参数校验。
 *
 * <p>翻页用 {@code beforeId} 而不是 offset：新冲突随时会插进来，offset 分页会把同一条记录吐两次或整条漏掉。</p>
 */
class PointIdempotencyConflictQueryTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withDatabaseName("seata_point")
            .withUsername("test")
            .withPassword("test");

    static {
        MYSQL.start();
        initSchema();
    }

    private JdbcTemplate jdbcTemplate;

    private PointIdempotencyConflictRepository repository;

    private PointIdempotencyConflictService service;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM point_idempotency_conflict");
        repository = new PointIdempotencyConflictRepository(jdbcTemplate);
        service = new PointIdempotencyConflictService(repository);
    }

    @Test
    @DisplayName("倒序返回，limit=2 时 hasMore 为真，用最后一条 id 翻页不重不漏")
    void pagesInDescendingOrder() {
        repository.insert("DEDUCT", "D-1", "u1", 10, "u2", 20);
        repository.insert("ADJUST", "A-1", "u1", 5, "u1", 6);
        repository.insert("CREDIT", "order-created:9", "u1", 7, "u1", 9);

        PointIdempotencyConflictSummary first = service.conflicts(null, 2, null);
        assertTrue(first.hasMore());
        assertEquals(2, first.conflicts().size());
        assertEquals("CREDIT", first.conflicts().get(0).kind(), "最后写入的排最前");
        assertEquals("ADJUST", first.conflicts().get(1).kind());

        Long cursor = first.conflicts().get(1).id();
        PointIdempotencyConflictSummary second = service.conflicts(null, 2, cursor);
        assertFalse(second.hasMore());
        assertEquals(1, second.conflicts().size());
        assertEquals("DEDUCT", second.conflicts().get(0).kind());
    }

    @Test
    @DisplayName("按 kind 过滤，kind 不区分大小写")
    void filtersByKind() {
        repository.insert("DEDUCT", "D-1", "u1", 10, "u2", 20);
        repository.insert("ADJUST", "A-1", "u1", 5, "u1", 6);

        PointIdempotencyConflictSummary summary = service.conflicts("deduct", null, null);
        assertEquals(1, summary.conflicts().size());
        assertEquals("DEDUCT", summary.conflicts().get(0).kind());
        assertEquals("DEDUCT", summary.kind(), "回显归一化后的取值，客户端不用自己再比一次");
    }

    @Test
    @DisplayName("明细带回两边账户与数量，expected 是库里那一笔")
    void returnsBothSides() {
        repository.insert("CREDIT", "order-created:9", "u1", 7, "u2", 9);

        PointIdempotencyConflictView view = service.conflicts(null, null, null).conflicts().get(0);
        assertEquals("order-created:9", view.bizKey());
        assertEquals("u1", view.expectedCode());
        assertEquals(7, view.expectedCount());
        assertEquals("u2", view.actualCode());
        assertEquals(9, view.actualCount());
    }

    @Test
    @DisplayName("kind 闭集之外的取值是 400，不静默返回空列表")
    void rejectsUnknownKind() {
        ApiException error = assertThrows(ApiException.class, () -> service.conflicts("STOCK", null, null));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
    }

    @Test
    @DisplayName("limit 与 beforeId 越界都是 400")
    void rejectsInvalidPaging() {
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.conflicts(null, 0, null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.conflicts(null, 101, null)).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST,
                assertThrows(ApiException.class, () -> service.conflicts(null, null, 0L)).getStatus());
    }

    @Test
    @DisplayName("空表返回空页，不带 kind 时回显 null")
    void emptyTable() {
        PointIdempotencyConflictSummary summary = service.conflicts(null, null, null);
        assertTrue(summary.conflicts().isEmpty());
        assertFalse(summary.hasMore());
        assertNull(summary.kind());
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
