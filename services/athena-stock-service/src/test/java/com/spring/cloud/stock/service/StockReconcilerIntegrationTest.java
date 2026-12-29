package com.spring.cloud.stock.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.stock.service.dto.StockAdjustRequest;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.entity.StockLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.AdjustMismatch;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.AdjustWithoutLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BalanceMismatch;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BrokenLink;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.DeductWithoutLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.MissingLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.OrphanAdjustLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.OrphanLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileRepository;
import com.spring.cloud.stock.service.reconcile.StockReconcileRounds;
import com.spring.cloud.stock.service.reconcile.StockReconciler;
import com.spring.cloud.stock.service.service.StockService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 库存对账的真实行为：真实 MySQL。
 *
 * <p>重点在「不误报」和「能定位」：正常库必须零条，四类问题各自只进自己那一栏，
 * 每条都带着能往下查的键（{@code commodityCode} / {@code id} / {@code deductNo}）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.profiles.active=dev",
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.discovery.enabled=false",
        "seata.enabled=false",
        "athena.stock.reconcile.enabled=false",
        "logging.file.name=target/logs/stock-reconciler-test.log"
})
class StockReconcilerIntegrationTest {

    private static final String PRODUCT = "product-1";

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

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

    @LocalServerPort
    private int port;

    @Autowired
    private StockService stockService;

    @Autowired
    private StockReconciler reconciler;

    @Autowired
    private StockReconcileRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private StockReconcileRounds rounds;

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
        jdbcTemplate.update("DELETE FROM stock_adjust");
        jdbcTemplate.update("DELETE FROM stock_tbl");
        rounds.clear();
    }

    @Test
    @DisplayName("正常库零误报：开账 + 扣两笔，四条检查全 0")
    void healthyDatabaseReportsNothing() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        stockService.deduct(new StockDeductRequest("R-1", PRODUCT, 30));
        stockService.deduct(new StockDeductRequest("R-2", PRODUCT, 10));

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(0, report.total(), "对账自己制造噪音等于没有");
        assertTrue(report.balanceMismatches().isEmpty());
        assertTrue(report.brokenLinks().isEmpty());
        assertTrue(report.deductsWithoutLedger().isEmpty());
        assertTrue(report.missingLedger().isEmpty());
        assertEquals(20, report.maxMismatch(), "默认上限 20");
    }

    @Test
    @DisplayName("真实调整写入后零误报：凭据与账本都在，三条新检查全 0")
    void adjustWrittenByServiceReportsNothing() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);

        stockService.adjust(new StockAdjustRequest("A-1", PRODUCT, 120, "盘点差异", "tester"));

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(0, report.total(), "一次正常调整不该被自己的对账报出来");
        assertTrue(report.adjustsWithoutLedger().isEmpty());
        assertTrue(report.orphanAdjustLedger().isEmpty());
        assertTrue(report.adjustMismatches().isEmpty());
    }

    @Test
    @DisplayName("凭据有、账本没有：报出来并带上盘点单号与差额")
    void findsAdjustWithoutLedger() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        adjustEvidence("A-1", PRODUCT, 120, 20, 100, 120, 0);
        adjustLedger("A-1", PRODUCT, 20, 120, 0);
        jdbcTemplate.update("DELETE FROM stock_ledger WHERE kind = 'ADJUST'");

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(1, report.adjustsWithoutLedger().size());
        AdjustWithoutLedger missing = report.adjustsWithoutLedger().get(0);
        assertEquals("A-1", missing.adjustNo());
        assertEquals(PRODUCT, missing.commodityCode());
        assertEquals(20, missing.delta());
        assertNotNull(missing.createdAt(), "要能看出是哪天调的");
    }

    @Test
    @DisplayName("账本覆盖不到的凭据不报、覆盖得到的照报：归档造成的缺失不是缺陷")
    void ignoresAdjustsOlderThanLedgerCoverage() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        // 账本最早一行挪到 190 天前：它代表「账本覆盖从这里开始」
        jdbcTemplate.update("UPDATE stock_ledger SET created_at = NOW(3) - INTERVAL 190 DAY");
        // 200 天前的凭据：它的账本行早该被归档删掉，不报
        adjustEvidence("A-OLD", PRODUCT, 80, -20, 100, 80, 200);
        // 100 天前的凭据没有账本行：在覆盖范围里，必须报
        adjustEvidence("A-IN", PRODUCT, 90, -10, 100, 90, 100);

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(1, report.adjustsWithoutLedger().size(), "只该报覆盖范围内的那一条");
        assertEquals("A-IN", report.adjustsWithoutLedger().get(0).adjustNo());
    }

    @Test
    @DisplayName("账本为空时一条都不报：账本被清过该看别的检查，不是「所有凭据都没账」")
    void reportsNothingWhenLedgerIsEmpty() {
        adjustEvidence("A-1", PRODUCT, 120, 20, 100, 120, 0);

        StockReconcileReport report = reconciler.reconcileOnce();

        assertTrue(report.adjustsWithoutLedger().isEmpty(), "MIN(created_at) 是 NULL 时不该退化成「全都缺」");
    }

    @Test
    @DisplayName("账本有 ADJUST 行、凭据找不到：带出 refNo 与账本 id，前缀不符的也报")
    void findsOrphanAdjustLedger() {
        adjustLedger("A-9", PRODUCT, 20, 120, 0);
        jdbcTemplate.update("INSERT INTO stock_ledger(commodity_code, kind, delta, balance_after, ref_no, "
                + "created_at) VALUES (?, 'ADJUST', 5, 105, 'manual-9', NOW(3))", PRODUCT);

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(2, report.orphanAdjustLedger().size(), "前缀不符也是来路不明，一起报");
        OrphanAdjustLedger byPrefix = report.orphanAdjustLedger().stream()
                .filter(o -> "adjust-A-9".equals(o.refNo())).findFirst().orElseThrow();
        assertTrue(byPrefix.ledgerId() > 0, "要能直接点进那一行");
        assertNotNull(byPrefix.createdAt());
        assertTrue(report.orphanAdjustLedger().stream().anyMatch(o -> "manual-9".equals(o.refNo())));
    }

    @Test
    @DisplayName("配对上了但字段不一样：商品、delta、余额三种各报一条，两侧数字都带出来")
    void findsAdjustMismatches() {
        seed("product-9", 120);
        openLedger("product-9");
        // 商品不一致：账本记到了另一个商品上
        adjustEvidence("A-1", "product-9", 120, 20, 100, 120, 0);
        adjustLedger("A-1", "product-8", 20, 120, 0);
        // delta 不一致：账本这边多 5
        adjustEvidence("A-2", "product-9", 120, 20, 100, 120, 0);
        adjustLedger("A-2", "product-9", 25, 120, 0);
        // 余额不一致：账本这边多 10
        adjustEvidence("A-3", "product-9", 120, 20, 100, 120, 0);
        adjustLedger("A-3", "product-9", 20, 130, 0);

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(3, report.adjustMismatches().size());
        AdjustMismatch commodity = adjustMismatch(report, "A-1");
        assertEquals("product-9", commodity.adjustCommodity());
        assertEquals("product-8", commodity.ledgerCommodity());
        AdjustMismatch delta = adjustMismatch(report, "A-2");
        assertEquals(20, delta.adjustDelta());
        assertEquals(25, delta.ledgerDelta());
        AdjustMismatch balance = adjustMismatch(report, "A-3");
        assertEquals(120, balance.adjustBalance());
        assertEquals(130, balance.ledgerBalance());
    }

    @Test
    @DisplayName("余额被改大、改小都能查出，diff 符号对得上")
    void findsBalanceMismatchesBothDirections() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        stockService.deduct(new StockDeductRequest("R-3", PRODUCT, 30));

        jdbcTemplate.update("UPDATE stock_tbl SET count = 95 WHERE commodity_code = ?", PRODUCT);
        BalanceMismatch larger = reconciler.reconcileOnce().balanceMismatches().get(0);
        assertEquals(95, larger.balance());
        assertEquals(70, larger.ledgerBalance());
        assertEquals(25, larger.diff(), "实际比账上多 25");

        jdbcTemplate.update("UPDATE stock_tbl SET count = 65 WHERE commodity_code = ?", PRODUCT);
        BalanceMismatch smaller = reconciler.reconcileOnce().balanceMismatches().get(0);
        assertEquals(-5, smaller.diff(), "实际比账上少 5");
    }

    @Test
    @DisplayName("账链断裂：改中间一笔的快照，给出具体 id 与差额，且不影响末笔的账实判定")
    void findsBrokenLink() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        stockService.deduct(new StockDeductRequest("R-4", PRODUCT, 30));
        stockService.deduct(new StockDeductRequest("R-5", PRODUCT, 10));

        Long middleId = jdbcTemplate.queryForObject(
                "SELECT id FROM stock_ledger WHERE ref_no = 'R-4'", Long.class);
        jdbcTemplate.update("UPDATE stock_ledger SET balance_after = 68 WHERE id = ?", middleId);

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(0, report.balanceMismatches().size(), "末笔没被动，账实仍然相符");
        // 改一笔会断两处：它自己（68 对不上 100-30）和它的下一笔（60 对不上 68-10）
        assertEquals(2, report.brokenLinks().size(), "断链是逐行的，前后各报一条");

        BrokenLink changed = report.brokenLinks().get(0);
        assertEquals(PRODUCT, changed.commodityCode());
        assertEquals(middleId.longValue(), changed.id());
        assertEquals(-30, changed.delta());
        assertEquals(68, changed.balanceAfter());
        assertEquals(100, changed.prevBalance());
        assertEquals(-2, changed.diff(), "68 - (100 - 30) = -2");

        BrokenLink next = report.brokenLinks().get(1);
        assertEquals(-10, next.delta());
        assertEquals(60, next.balanceAfter());
        assertEquals(68, next.prevBalance());
        assertEquals(2, next.diff(), "60 - (68 - 10) = 2");
    }

    @Test
    @DisplayName("扣减有记录但没有账：开账后的能被抓到，开账前的不报")
    void findsDeductsWithoutLedgerOnlyAfterOpening() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        // 开账之前的扣减：没有余额快照、补不出账，报出来只会是噪音
        jdbcTemplate.update("INSERT INTO stock_deduct(deduct_no, commodity_code, count, created_at) "
                + "VALUES ('R-old', ?, 3, NOW(3) - INTERVAL 2 DAY)", PRODUCT);
        // 开账之后的扣减：必须被抓到
        jdbcTemplate.update("INSERT INTO stock_deduct(deduct_no, commodity_code, count, created_at) "
                + "VALUES ('R-ghost', ?, 4, NOW(3) + INTERVAL 1 SECOND)", PRODUCT);

        List<DeductWithoutLedger> missing = reconciler.reconcileOnce().deductsWithoutLedger();

        assertEquals(1, missing.size());
        assertEquals("R-ghost", missing.get(0).deductNo());
        assertEquals(4, missing.get(0).count());
    }

    @Test
    @DisplayName("有库存但从未记账：新商品单列一栏，不与账实不符混在一起")
    void findsMissingLedger() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        jdbcTemplate.update("INSERT INTO stock_tbl(commodity_code, count) VALUES ('product-new', 5)");

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(1, report.missingLedger().size());
        MissingLedger missing = report.missingLedger().get(0);
        assertEquals("product-new", missing.commodityCode());
        assertEquals(5, missing.balance());
        assertEquals(0, report.balanceMismatches().size(), "没账可对的商品不进账实那一栏");
    }

    @Test
    @DisplayName("有账没货：账本还在、商品行没了，按商品聚合成一条并计入 total")
    void reportsLedgerRowsWithoutCommodity() {
        // 只写账、不建商品行：这就是「删商品忘了清账」留在库里的样子
        ledger("product-gone", 10, 10, "opening-gone");
        ledger("product-gone", -3, 7, "R-gone-1");
        ledger("product-gone", -2, 5, "R-gone-2");

        StockReconcileReport report = reconciler.reconcileOnce();

        assertEquals(1, report.orphanLedger().size(), "三笔账是同一个商品，只报一条");
        OrphanLedger orphan = report.orphanLedger().get(0);
        assertEquals("product-gone", orphan.commodityCode());
        assertEquals(3, orphan.ledgerRows());
        Long lastId = jdbcTemplate.queryForObject(
                "SELECT MAX(id) FROM stock_ledger WHERE commodity_code = 'product-gone'", Long.class);
        assertEquals(lastId == null ? -1L : lastId.longValue(), orphan.lastId(), "给的是最新那一笔，手工核对的入口");
        assertEquals(1, report.total(), "这一条也要算进合计，否则告警看不见它");
        assertTrue(report.missingLedger().isEmpty(), "它不是「从未记账」：那个方向从商品行出发");
        assertTrue(report.balanceMismatches().isEmpty(), "商品行都没了，账实那一栏 JOIN 不上");
    }

    @Test
    @DisplayName("商品行还在就不报有账没货：防 NOT EXISTS 写成 EXISTS")
    void noOrphanWhenCommodityExists() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        stockService.deduct(new StockDeductRequest("R-9", PRODUCT, 30));

        StockReconcileReport report = reconciler.reconcileOnce();

        assertTrue(report.orphanLedger().isEmpty(), "账与商品行都在，这条不该响");
        assertEquals(0, report.total());
    }

    @Test
    @DisplayName("max-mismatch 截断生效：3 条不一致、上限 2，只回 2 条但计数按实际查到的算")
    void truncatesPerCheck() {
        for (int i = 1; i <= 3; i++) {
            String code = "product-t" + i;
            seed(code, 100);
            openLedger(code);
            stockService.deduct(new StockDeductRequest("R-t" + i, code, 10));
            jdbcTemplate.update("UPDATE stock_tbl SET count = 80 WHERE commodity_code = ?", code);
        }
        StockReconciler limited = new StockReconciler(repository, new SimpleMeterRegistry(), 2);

        StockReconcileReport report = limited.reconcileOnce();

        assertEquals(2, report.balanceMismatches().size(), "上限 2 就只回 2 条");
        assertEquals(2, report.total());
        assertEquals(2, report.maxMismatch());
    }

    @Test
    @DisplayName("指标：Counter 累计、Gauge 反映最近一轮，都不带商品标签")
    void recordsMetrics() {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        stockService.deduct(new StockDeductRequest("R-6", PRODUCT, 30));

        double before = counter();
        assertEquals(0, reconciler.reconcileOnce().total());
        assertEquals(before, counter(), 1e-9, "全对时不加计数");

        jdbcTemplate.update("UPDATE stock_tbl SET count = 95 WHERE commodity_code = ?", PRODUCT);
        assertEquals(1, reconciler.reconcileOnce().total());
        assertEquals(before + 1, counter(), 1e-9);
        assertEquals(1.0, gauge(), 1e-9, "Gauge 是最近一轮");

        jdbcTemplate.update("UPDATE stock_tbl SET count = 70 WHERE commodity_code = ?", PRODUCT);
        assertEquals(0, reconciler.reconcileOnce().total());
        assertEquals(0.0, gauge(), 1e-9, "修好之后 Gauge 要回 0");
        assertEquals(before + 1, counter(), 1e-9, "Counter 只增不减");
    }

    @Test
    @DisplayName("HTTP：缓存空时 GET /stock/reconciler 退回现查，标 LIVE，四类明细在 report 里")
    void httpEndpointFallsBackToLive() throws Exception {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        stockService.deduct(new StockDeductRequest("R-7", PRODUCT, 30));
        jdbcTemplate.update("UPDATE stock_tbl SET count = 95 WHERE commodity_code = ?", PRODUCT);

        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/stock/reconciler")).GET().build();
        HttpResponse<String> response = CLIENT.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertEquals(200, response.statusCode(), response.body());
        JSONObject body = JSON.parseObject(response.body());
        assertEquals("0", body.getString("code"));
        JSONObject data = body.getJSONObject("data");
        assertEquals("LIVE", data.getString("source"), "缓存空着，这一份是现查的");
        assertTrue(data.getBooleanValue("success"));
        assertNull(data.get("round"), "现查不参与缓存，没有轮次号");
        assertEquals(0, data.getIntValue("ageMinutes"));
        JSONObject report = data.getJSONObject("report");
        assertEquals(1, report.getIntValue("total"));
        assertEquals(1, report.getJSONArray("balanceMismatches").size());
        assertEquals(PRODUCT,
                report.getJSONArray("balanceMismatches").getJSONObject(0).getString("commodityCode"));
        assertTrue(report.getJSONArray("brokenLinks").isEmpty());
        assertFalse(report.getString("checkedAt").isBlank(), "带检查时间");
    }

    @Test
    @DisplayName("HTTP：缓存里有调度轮时默认读它，标 CACHED，库里明明不平也不去扫")
    void httpEndpointReadsCachedRound() throws Exception {
        seed(PRODUCT, 100);
        openLedger(PRODUCT);
        stockService.deduct(new StockDeductRequest("R-8", PRODUCT, 30));
        jdbcTemplate.update("UPDATE stock_tbl SET count = 95 WHERE commodity_code = ?", PRODUCT);
        rounds.record(new StockReconcileReport(ZonedDateTime.now(), 20, List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), 0), 836);

        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/stock/reconciler")).GET().build();
        HttpResponse<String> response = CLIENT.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

        assertEquals(200, response.statusCode(), response.body());
        JSONObject data = JSON.parseObject(response.body()).getJSONObject("data");
        assertEquals("CACHED", data.getString("source"));
        assertEquals(1, data.getIntValue("round"));
        assertEquals(836, data.getLongValue("durationMillis"));
        assertEquals(0, data.getJSONObject("report").getIntValue("total"),
                "回的是缓存那一轮：现查会看到 1 条账实不符");
    }

    private double counter() {
        var counter = meterRegistry.find(StockReconciler.MISMATCH_METRIC).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private double gauge() {
        var gauge = meterRegistry.find(StockReconciler.LAST_MISMATCH_METRIC).gauge();
        return gauge == null ? -1.0 : gauge.value();
    }

    /**
     * 给一个商品开账（等价于 {@code docs/sql/stock.sql} 末尾那条语句的单商品版）。
     */
    private void openLedger(String commodityCode) {
        jdbcTemplate.update(OPENING_SQL_ONE, commodityCode, commodityCode);
    }

    private static final String OPENING_SQL_ONE = """
            INSERT INTO stock_ledger (commodity_code, kind, delta, balance_after, ref_no, created_at)
            SELECT s.commodity_code, 'IN', s.count, s.count, CONCAT('opening-', s.commodity_code), NOW(3)
            FROM stock_tbl s
            WHERE s.commodity_code = ? AND s.count > 0
              AND NOT EXISTS (SELECT 1 FROM stock_ledger l WHERE l.commodity_code = ?)""";

    /**
     * 直接写一笔账，不建商品行——用来构造「有账没货」。
     */
    private void ledger(String commodityCode, int delta, int balanceAfter, String refNo) {
        jdbcTemplate.update("INSERT INTO stock_ledger(commodity_code, kind, delta, balance_after, ref_no, "
                        + "created_at) VALUES (?, ?, ?, ?, ?, NOW(3))", commodityCode, delta < 0 ? "OUT" : "IN",
                delta, balanceAfter, refNo);
    }

    /**
     * 直接写一条调整凭据。服务层不提供删/改，造残缺状态只能直连库。
     */
    private void adjustEvidence(String adjustNo, String commodityCode, int targetCount, int delta,
                                int balanceBefore, int balanceAfter, int daysAgo) {
        jdbcTemplate.update("INSERT INTO stock_adjust(adjust_no, commodity_code, target_count, delta, "
                        + "balance_before, balance_after, reason, operator, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, '盘点差异', 'tester', NOW(3) - INTERVAL ? DAY)",
                adjustNo, commodityCode, targetCount, delta, balanceBefore, balanceAfter, daysAgo);
    }

    /**
     * 直接写一笔调整账，{@code ref_no} 按生产口径拼 {@code adjust-<adjustNo>}。
     */
    private void adjustLedger(String adjustNo, String commodityCode, int delta, int balanceAfter,
                              int daysAgo) {
        jdbcTemplate.update("INSERT INTO stock_ledger(commodity_code, kind, delta, balance_after, ref_no, "
                        + "created_at) VALUES (?, 'ADJUST', ?, ?, ?, NOW(3) - INTERVAL ? DAY)",
                commodityCode, delta, balanceAfter, StockLedger.ADJUST_PREFIX + adjustNo, daysAgo);
    }

    private static AdjustMismatch adjustMismatch(StockReconcileReport report, String adjustNo) {
        return report.adjustMismatches().stream()
                .filter(mismatch -> adjustNo.equals(mismatch.adjustNo()))
                .findFirst()
                .orElseThrow();
    }

    private void seed(String commodityCode, int count) {
        jdbcTemplate.update("INSERT INTO stock_tbl(commodity_code, count) VALUES (?, ?)", commodityCode, count);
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
