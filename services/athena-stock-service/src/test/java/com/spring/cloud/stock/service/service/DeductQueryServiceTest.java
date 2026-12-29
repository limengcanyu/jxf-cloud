package com.spring.cloud.stock.service.service;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockDeductQueryRequest;
import com.spring.cloud.stock.service.dto.StockDeductQueryResult;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 批量查扣减：给订单侧对账用的只读接口，真 MySQL 起表。
 *
 * <p>重点是三件容易糊过去的事：查不到的号不出现、{@code ledgered} 只认 {@code OUT} 账、
 * 空白号报 400 而不是静默丢掉。</p>
 */
class DeductQueryServiceTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_stock")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
    }

    private JdbcTemplate jdbcTemplate;

    private DeductQueryService service;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM stock_ledger");
        jdbcTemplate.update("DELETE FROM stock_deduct");
        service = new DeductQueryService(jdbcTemplate);
    }

    @Test
    @DisplayName("命中返回数量与商品码，没记过账的 ledgered=false")
    void returnsDeductsWithoutLedger() {
        insertDeduct("order-1", "p1", 2);
        insertDeduct("order-2", "p2", 1);

        StockDeductQueryResult result = service.query(new StockDeductQueryRequest(List.of("order-1", "order-2")));

        assertEquals(2, result.items().size());
        Map<String, StockDeductQueryResult.Item> byNo = index(result);
        assertEquals(2, byNo.get("order-1").count());
        assertEquals("p1", byNo.get("order-1").commodityCode());
        assertEquals(false, byNo.get("order-1").ledgered());
    }

    @Test
    @DisplayName("有 OUT 账本行才是 ledgered=true，其它 kind 的账不算")
    void ledgeredOnlyCountsOutKind() {
        insertDeduct("order-1", "p1", 1);
        insertDeduct("order-2", "p1", 1);
        insertLedger("p1", "OUT", -1, 99, "order-1");
        insertLedger("p1", "ADJUST", -1, 98, "order-2");

        Map<String, StockDeductQueryResult.Item> byNo = index(
                service.query(new StockDeductQueryRequest(List.of("order-1", "order-2"))));

        assertTrue(byNo.get("order-1").ledgered(), "OUT 且 ref_no 对得上才算记了账");
        assertEquals(false, byNo.get("order-2").ledgered(), "调整单不是这笔扣减的凭证");
    }

    @Test
    @DisplayName("查不到的号不出现在 items 里：订单侧按「请求了但没有」判缺扣")
    void omitsUnknownDeductNos() {
        insertDeduct("order-1", "p1", 1);

        StockDeductQueryResult result = service.query(new StockDeductQueryRequest(List.of("order-1", "order-999")));

        assertEquals(1, result.items().size());
        assertEquals("order-1", result.items().get(0).deductNo());
    }

    @Test
    @DisplayName("重复号只查一次，不加长 IN 列表")
    void deduplicatesRequest() {
        insertDeduct("order-1", "p1", 1);

        StockDeductQueryResult result = service.query(
                new StockDeductQueryRequest(List.of("order-1", " order-1 ", "order-1")));

        assertEquals(1, result.items().size());
    }

    @Test
    @DisplayName("空请求、空数组、空元素一律 400——静默丢掉会让调用方以为查过了")
    void rejectsEmptyInput() {
        assertThrows(ApiException.class, () -> service.query(null));
        assertThrows(ApiException.class, () -> service.query(new StockDeductQueryRequest(null)));
        assertThrows(ApiException.class, () -> service.query(new StockDeductQueryRequest(List.of())));
        assertThrows(ApiException.class, () -> service.query(new StockDeductQueryRequest(List.of(" "))));

        ApiException error = assertThrows(ApiException.class,
                () -> service.query(new StockDeductQueryRequest(java.util.Arrays.asList("order-1", null))));
        assertEquals("400", error.getCode());
    }

    @Test
    @DisplayName("超过单批上限直接 400，不再拼接 SQL")
    void rejectsTooManyDeductNos() {
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i <= DeductQueryService.MAX_DEDUCT_NOS; i++) {
            tooMany.add("order-" + i);
        }

        ApiException error = assertThrows(ApiException.class,
                () -> service.query(new StockDeductQueryRequest(tooMany)));

        assertEquals("400", error.getCode());
        assertTrue(error.getMessage().contains("200"));
    }

    @Test
    @DisplayName("单个号超过 64 字符直接 400，不截断")
    void rejectsTooLongDeductNo() {
        String tooLong = "x".repeat(65);

        ApiException error = assertThrows(ApiException.class,
                () -> service.query(new StockDeductQueryRequest(List.of(tooLong))));

        assertEquals("400", error.getCode());
    }

    @Test
    @DisplayName("满 200 个号可以查（边界本身合法）")
    void acceptsExactlyMaxDeductNos() {
        for (int i = 0; i < DeductQueryService.MAX_DEDUCT_NOS; i++) {
            insertDeduct("order-" + i, "p1", 1);
        }

        StockDeductQueryResult result = service.query(
                new StockDeductQueryRequest(java.util.stream.IntStream.range(0, DeductQueryService.MAX_DEDUCT_NOS)
                        .mapToObj(i -> "order-" + i).toList()));

        assertEquals(DeductQueryService.MAX_DEDUCT_NOS, result.items().size());
    }

    private static Map<String, StockDeductQueryResult.Item> index(StockDeductQueryResult result) {
        return result.items().stream()
                .collect(Collectors.toMap(StockDeductQueryResult.Item::deductNo, Function.identity()));
    }

    private void insertDeduct(String deductNo, String commodityCode, int count) {
        jdbcTemplate.update("INSERT INTO stock_deduct(deduct_no, commodity_code, count, created_at) VALUES (?, ?, ?, ?)",
                deductNo, commodityCode, count, LocalDateTime.now());
    }

    private void insertLedger(String commodityCode, String kind, int delta, int balanceAfter, String refNo) {
        jdbcTemplate.update("INSERT INTO stock_ledger(commodity_code, kind, delta, balance_after, ref_no, "
                + "created_at) VALUES (?, ?, ?, ?, ?, ?)",
                commodityCode, kind, delta, balanceAfter, refNo, LocalDateTime.now());
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/stock.sql");
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(),
                MYSQL.getUsername(), MYSQL.getPassword());
             java.sql.Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = rawSql.lines()
                        .filter(line -> !line.trim().startsWith("--"))
                        .reduce("", (left, right) -> left + "\n" + right)
                        .trim();
                if (!sql.isEmpty()) {
                    statement.execute(sql);
                }
            }
        } catch (java.sql.SQLException e) {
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
