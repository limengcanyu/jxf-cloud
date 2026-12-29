package com.spring.cloud.stock.service;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.service.StockService;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 库存账本的真实行为：真实 MySQL。
 *
 * <p>验的不是「插了一行」，而是四件容易写错的事：扣减与记账同事务（扣了没记 / 记了没扣都要能发现）、
 * 幂等重放不重复记账、并发下 {@code balance_after} 的链不会写交错、以及三条 CHECK 与一个唯一键
 * 真的在库里生效（写在文档里不算，得让数据库拦住）。</p>
 */
@SpringBootTest(properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "logging.file.name=target/logs/stock-ledger-test.log"
})
class StockLedgerIntegrationTest {

    private static final String PRODUCT = "product-1";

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

    @Autowired
    private StockService stockService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void overrides(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @BeforeEach
    void clean() {
        jdbcTemplate.update("DELETE FROM stock_ledger");
        jdbcTemplate.update("DELETE FROM stock_deduct");
        jdbcTemplate.update("DELETE FROM stock_tbl");
    }

    @Test
    @DisplayName("扣减成功写一行 OUT：delta 为负、快照是扣完之后的余额、ref_no 用 deductNo")
    void writesOutLedgerRow() {
        seed(PRODUCT, 100);

        stockService.deduct(new StockDeductRequest("L-basic", PRODUCT, 30));

        var row = jdbcTemplate.queryForMap(
                "SELECT kind, delta, balance_after, ref_no FROM stock_ledger WHERE commodity_code = ?", PRODUCT);
        assertEquals("OUT", row.get("kind"));
        assertEquals(-30, ((Number) row.get("delta")).intValue());
        assertEquals(70, ((Number) row.get("balance_after")).intValue(), "快照必须是扣完之后的余额");
        assertEquals("L-basic", row.get("ref_no"));
    }

    @Test
    @DisplayName("同一 deductNo 重放不再记账：账本只有第一次那一行")
    void replayDoesNotWriteSecondRow() {
        seed(PRODUCT, 100);

        stockService.deduct(new StockDeductRequest("L-replay", PRODUCT, 10));
        stockService.deduct(new StockDeductRequest("L-replay", PRODUCT, 10));

        assertEquals(1, ledgerCount(), "重放走的是幂等命中路径，不该走到记账");
        assertEquals(90, stock());
    }

    @Test
    @DisplayName("库存不足整笔回滚：幂等记录与账本都不留行")
    void insufficientRollsBackLedger() {
        seed(PRODUCT, 2);

        ApiException exception = assertThrows(ApiException.class,
                () -> stockService.deduct(new StockDeductRequest("L-insufficient", PRODUCT, 5)));

        assertEquals(HttpStatus.CONFLICT, exception.getStatus());
        assertEquals(0, ledgerCount(), "409 会回滚事务，账本不能留下孤儿行");
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM stock_deduct", Integer.class));
        assertEquals(2, stock());
    }

    @Test
    @DisplayName("Seata 演示分支抛异常时也不记账")
    void simulatedBranchWritesNothing() {
        seed("product-2", 100);

        assertThrows(RuntimeException.class,
                () -> stockService.deduct(new StockDeductRequest("L-seata", "product-2", 1)));

        assertEquals(0, ledgerCount());
        assertEquals(100, stockOf("product-2"));
    }

    @Test
    @DisplayName("并发扣减账链连续：20 笔各扣 1，快照从 99 一路到 80，末笔等于余额")
    void concurrentDeductsKeepChainContinuous() throws Exception {
        seed(PRODUCT, 100);

        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String deductNo = "L-conc-" + i;
            tasks.add(() -> {
                stockService.deduct(new StockDeductRequest(deductNo, PRODUCT, 1));
                return "ok";
            });
        }
        assertEquals(20, runConcurrently(tasks).stream().filter("ok"::equals).count());

        List<Integer> balances = jdbcTemplate.queryForList(
                "SELECT balance_after FROM stock_ledger WHERE commodity_code = ? ORDER BY id", Integer.class,
                PRODUCT);
        assertEquals(20, balances.size(), "20 笔就是 20 行账");
        for (int i = 0; i < 20; i++) {
            assertEquals(99 - i, balances.get(i),
                    "第 " + (i + 1) + " 笔的快照必须是 99-" + i + "，交错写会让这里对不上");
        }
        assertEquals(80, stock(), "末笔快照要等于余额");
        assertEquals(balances.get(19), stock(), "账实相符");
    }

    @Test
    @DisplayName("数据库拦住非法 kind：DEDUCT 这类拼法写不进去")
    void schemaRejectsUnknownKind() {
        seed(PRODUCT, 10);

        assertThrows(Exception.class, () -> insertLedger(PRODUCT, "DEDUCT", -1, 9, "bad-kind"));
        assertEquals(0, ledgerCount());
    }

    @Test
    @DisplayName("数据库拦住方向错的 OUT：出库必须是负数")
    void schemaRejectsPositiveOut() {
        seed(PRODUCT, 10);

        assertThrows(Exception.class, () -> insertLedger(PRODUCT, "OUT", 1, 11, "bad-dir"));
        assertEquals(0, ledgerCount());
    }

    @Test
    @DisplayName("数据库拦住零变动：非 OUT 的 delta 不能是 0")
    void schemaRejectsZeroDelta() {
        seed(PRODUCT, 10);

        assertThrows(Exception.class, () -> insertLedger(PRODUCT, "ADJUST", 0, 10, "zero"));
        assertEquals(0, ledgerCount());
    }

    @Test
    @DisplayName("唯一键拦住重复记账：同一个 (kind, ref_no) 只能有一行")
    void schemaRejectsDuplicateKindRef() {
        seed(PRODUCT, 10);

        insertLedger(PRODUCT, "OUT", -1, 9, "dup");
        assertThrows(Exception.class, () -> insertLedger(PRODUCT, "OUT", -1, 8, "dup"));
        assertEquals(1, ledgerCount());
    }

    @Test
    @DisplayName("开账语句幂等：跑两次每个商品仍只有一行期初")
    void openingIsIdempotent() {
        seed(PRODUCT, 100);
        seed("product-3", 40);

        jdbcTemplate.update(OPENING_SQL);
        jdbcTemplate.update(OPENING_SQL);

        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_ledger WHERE commodity_code = ? AND kind = 'IN'", Integer.class,
                PRODUCT));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM stock_ledger WHERE commodity_code = 'product-3' AND kind = 'IN'",
                Integer.class));
        assertEquals(100, jdbcTemplate.queryForObject(
                "SELECT balance_after FROM stock_ledger WHERE commodity_code = ?", Integer.class, PRODUCT),
                "期初快照取当下余额");
    }

    /**
     * 与 {@code docs/sql/stock.sql} 末尾的开账语句保持一致（那里跑在真实初始化里，这里跑在测试里）。
     */
    private static final String OPENING_SQL = """
            INSERT INTO stock_ledger (commodity_code, kind, delta, balance_after, ref_no, created_at)
            SELECT s.commodity_code, 'IN', s.count, s.count, CONCAT('opening-', s.commodity_code), NOW(3)
            FROM stock_tbl s
            WHERE s.count > 0
              AND NOT EXISTS (SELECT 1 FROM stock_ledger l WHERE l.commodity_code = s.commodity_code)""";

    private void insertLedger(String commodityCode, String kind, int delta, int balanceAfter, String refNo) {
        jdbcTemplate.update("INSERT INTO stock_ledger(commodity_code, kind, delta, balance_after, ref_no, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, NOW(3))",
                commodityCode, kind, delta, balanceAfter, refNo);
    }

    private int ledgerCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM stock_ledger", Integer.class);
    }

    private void seed(String commodityCode, int count) {
        jdbcTemplate.update("INSERT INTO stock_tbl(commodity_code, count) VALUES (?, ?)", commodityCode, count);
    }

    private int stock() {
        return stockOf(PRODUCT);
    }

    private int stockOf(String commodityCode) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count FROM stock_tbl WHERE commodity_code = ?", Integer.class, commodityCode);
        return count == null ? -1 : count;
    }

    private static List<String> runConcurrently(List<Callable<String>> tasks) throws Exception {
        // 线程数与屏障方数必须相等：屏障凑不够方数会一直等到超时（第一版线程池限 8、
        // 屏障要 20 方，20 笔并发直接 BrokenBarrierException）
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (Callable<String> task : tasks) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<String> results = new ArrayList<>();
            for (Future<String> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/stock.sql");
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(),
                MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            for (String rawSql : schema.split(";")) {
                String sql = Arrays.stream(rawSql.split("\n"))
                        .filter(line -> !line.trim().startsWith("--"))
                        .collect(Collectors.joining("\n"))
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
