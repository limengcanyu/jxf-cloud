package com.spring.cloud.order.service.reconcile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.feign.StockFeignClient;
import com.spring.cloud.order.service.feign.dto.StockDeductCommand;
import com.spring.cloud.order.service.feign.dto.StockDeductQueryCommand;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 订单侧履约对账：真 MySQL 造订单，Feign 用桩替掉库存服务。
 *
 * <p>桩返回的是「Feign 真实反序列化后的样子」——{@code Result.data} 是 {@code Map}，
 * 不是 {@code StockDeductQueryView}，这样 {@code ObjectMapper.convertValue} 那条路径才算被测到。</p>
 */
class OrderReconcilerTest {

    private static final MySQLContainer MYSQL = new MySQLContainer(DockerImageName.parse("mysql:8.4"))
            .withLabel("io.jxf.project", "jxf-cloud")
            .withDatabaseName("seata_order")
            .withUsername("test")
            .withPassword("test")
            .withUrlParam("connectTimeout", "5000")
            .withUrlParam("socketTimeout", "60000");

    static {
        MYSQL.start();
        initSchema();
    }

    private JdbcTemplate jdbcTemplate;

    private SimpleMeterRegistry registry;

    private final List<List<String>> batches = new ArrayList<>();

    private volatile Function<List<String>, Result> responder = deductNos -> ok(deducted(deductNos));

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUsername(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.update("DELETE FROM order_tbl");
        jdbcTemplate.update("DELETE FROM order_request");
        // AUTO_INCREMENT 不随 DELETE 归零：不重置的话 id 会从上一例继续涨，断言里的 order-1 就找不到单了
        jdbcTemplate.execute("ALTER TABLE order_tbl AUTO_INCREMENT = 1");
        registry = new SimpleMeterRegistry();
        batches.clear();
        responder = deductNos -> ok(deducted(deductNos));
    }

    @Test
    @DisplayName("全对时 total 为 0，扫到的 id 区间与笔数正确")
    void passesWhenEverythingMatches() {
        insertOrder("p1", 1, "STOCK");
        insertOrder("p2", 1, "STOCK");
        insertOrder("p3", 1, "STOCK");

        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(0, report.total());
        assertEquals(3, report.scanned());
        assertEquals(1, report.fromId());
        assertEquals(3, report.toId());
        assertEquals(0, report.unclassified());
        assertTrue(report.missingDeduct().isEmpty());
        assertTrue(report.countMismatch().isEmpty());
        assertTrue(report.notLedgered().isEmpty());
    }

    @Test
    @DisplayName("订单在、库存说没扣：报 missing-deduct，带 orderId 与期望幂等键")
    void reportsMissingDeduct() {
        insertOrder("p1", 1, "STOCK");
        insertOrder("p2", 1, "STOCK");
        responder = deductNos -> ok(deducted(deductNos.stream().filter(no -> !no.equals("order-1")).toList()));

        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(1, report.missingDeduct().size());
        OrderReconcileReport.MissingDeduct missing = report.missingDeduct().get(0);
        assertEquals(1, missing.orderId());
        assertEquals("order-1", missing.deductNo());
        assertEquals("p1", missing.commodityCode());
        assertEquals(1, missing.count());
        assertEquals(1, report.total());
    }

    @Test
    @DisplayName("两边都在但数量不同：报 count-mismatch，两个数都带出来")
    void reportsCountMismatch() {
        insertOrder("p1", 5, "STOCK");
        responder = deductNos -> ok(List.of(item(deductNos.get(0), "p1", 3, true)));

        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(1, report.countMismatch().size());
        OrderReconcileReport.CountMismatch mismatch = report.countMismatch().get(0);
        assertEquals(5, mismatch.orderCount());
        assertEquals(3, mismatch.stockCount());
        assertTrue(report.notLedgered().isEmpty(), "数量不符但账记了，不该同时报未记账");
    }

    @Test
    @DisplayName("扣了但账本没记：报 not-ledgered")
    void reportsNotLedgered() {
        insertOrder("p1", 1, "STOCK");
        responder = deductNos -> ok(List.of(item(deductNos.get(0), "p1", 1, false)));

        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(1, report.notLedgered().size());
        assertEquals("order-1", report.notLedgered().get(0).deductNo());
        assertEquals(0, report.missingDeduct().size());
        assertEquals(0, report.countMismatch().size());
    }

    @Test
    @DisplayName("数量不符且没记账：两条都要报，不是二选一")
    void reportsBothWhenCountDiffersAndNotLedgered() {
        insertOrder("p1", 5, "STOCK");
        responder = deductNos -> ok(List.of(item(deductNos.get(0), "p1", 2, false)));

        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(2, report.total());
        assertEquals(1, report.countMismatch().size());
        assertEquals(1, report.notLedgered().size());
    }

    @Test
    @DisplayName("POINT 单不参与、历史单（kind 为空）也不参与，只报 unclassified 个数")
    void skipsPointAndUnclassifiedOrders() {
        insertOrder("p1", 1, "STOCK");
        insertOrder("point-1", 10, "POINT");
        insertOrder("legacy", 1, null);
        insertOrder("legacy-2", 1, null);

        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(4, report.scanned());
        assertEquals(2, report.unclassified());
        assertEquals(1, batches.size());
        assertEquals(List.of("order-1"), batches.get(0), "只有 STOCK 单该去问库存");
        assertEquals(0, report.total());
    }

    @Test
    @DisplayName("超过 batch-size 分批问：250 笔、每批 200 → 两批 200+50")
    void splitsIntoBatches() {
        for (int i = 0; i < 250; i++) {
            insertOrder("p" + i, 1, "STOCK");
        }

        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(2, batches.size());
        assertEquals(200, batches.get(0).size());
        assertEquals(50, batches.get(1).size());
        assertEquals(250, report.scanned());
        assertEquals(0, report.total());
    }

    @Test
    @DisplayName("库存返回非 0：整轮抛 503，一条结论都不产出")
    void failsWholeRoundWhenStockRejects() {
        insertOrder("p1", 1, "STOCK");
        insertOrder("p2", 1, "STOCK");
        responder = deductNos -> Result.builder().code("503").message("下游服务已熔断，请稍后重试").build();

        OrderReconciler reconciler = reconciler(200, 20);

        ApiException error = assertThrows(ApiException.class, () -> reconciler.reconcileOnce(null, null));
        assertTrue(error.getMessage().contains("没有结论"), "失败必须说清「这一轮没结论」，不能返回空报告");
    }

    @Test
    @DisplayName("库存无响应（Feign 降级返回 null）：同样整轮失败")
    void failsWholeRoundWhenStockReturnsNull() {
        insertOrder("p1", 1, "STOCK");
        responder = deductNos -> null;

        OrderReconciler reconciler = reconciler(200, 20);

        assertThrows(ApiException.class, () -> reconciler.reconcileOnce(null, null));
    }

    @Test
    @DisplayName("订单表为空：扫 0 笔、id 区间为空、total 为 0，不打库存服务")
    void handlesEmptyTable() {
        OrderReconcileReport report = reconciler(200, 20).reconcileOnce(null, null);

        assertEquals(0, report.scanned());
        assertNull(report.fromId());
        assertNull(report.toId());
        assertEquals(0, report.total());
        assertTrue(batches.isEmpty(), "没有单要核对时不该白问一次库存");
    }

    @Test
    @DisplayName("明细按 max-mismatch 截断，但 total 仍是真实条数")
    void truncatesDetailsButKeepsTotal() {
        for (int i = 0; i < 5; i++) {
            insertOrder("p" + i, 1, "STOCK");
        }
        responder = deductNos -> ok(List.of());

        OrderReconcileReport report = reconciler(200, 2).reconcileOnce(null, null);

        assertEquals(2, report.maxMismatch());
        assertEquals(2, report.missingDeduct().size());
        assertEquals(5, report.total(), "截断只截明细，不能把总数也截了");
    }

    @Test
    @DisplayName("limit 与 maxId 生效：只扫 id 最大的 2 笔，且不超过给定上界")
    void honoursLimitAndMaxId() {
        for (int i = 1; i <= 5; i++) {
            insertOrder("p" + i, 1, "STOCK");
        }

        OrderReconcileReport limited = reconciler(200, 20).reconcileOnce(2, null);
        assertEquals(2, limited.scanned());
        assertEquals(5, limited.toId());
        assertEquals(4, limited.fromId());

        batches.clear();
        OrderReconcileReport bounded = reconciler(200, 20).reconcileOnce(null, 2);
        assertEquals(2, bounded.scanned());
        assertEquals(2, bounded.toId());
        assertEquals(1, bounded.fromId());
    }

    @Test
    @DisplayName("指标：按 check 分标签累计，last.mismatch 取最后一轮")
    void recordsMetrics() {
        insertOrder("p1", 1, "STOCK");
        insertOrder("p2", 2, "STOCK");
        responder = deductNos -> ok(List.of(item("order-1", "p1", 1, false)));

        OrderReconciler reconciler = reconciler(200, 20);
        reconciler.reconcileOnce(null, null);

        assertEquals(1.0, registry.get(OrderReconciler.MISMATCH_METRIC)
                .tag("check", "missing-deduct").counter().count());
        assertEquals(1.0, registry.get(OrderReconciler.MISMATCH_METRIC)
                .tag("check", "not-ledgered").counter().count());
        assertEquals(0.0, registry.get(OrderReconciler.MISMATCH_METRIC)
                .tag("check", "count-mismatch").counter().count());
        assertEquals(2.0, registry.get(OrderReconciler.LAST_MISMATCH_METRIC).gauge().value());
    }

    @Test
    @DisplayName("参数校验：batch-size 只能 1~200，max-mismatch 必须大于 0")
    void rejectsInvalidConfiguration() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> reconciler(0, 20)).getMessage()
                .contains("batch-size"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> reconciler(201, 20)).getMessage()
                .contains("batch-size"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> reconciler(200, 0)).getMessage()
                .contains("max-mismatch"));
    }

    @Test
    @DisplayName("端点：缓存还空着时退回现查，标 LIVE")
    void endpointReturnsReport() {
        insertOrder("p1", 1, "STOCK");
        OrderReconcilerController controller = new OrderReconcilerController(reconciler(200, 20),
                new OrderReconcileRounds());

        Result result = controller.reconciler(null, null, null);

        assertEquals(Result.SUCCESS_CODE, result.getCode());
        OrderReconcileView view = (OrderReconcileView) result.getData();
        assertEquals(OrderReconcileView.SOURCE_LIVE, view.source());
        assertNull(view.round(), "现查这一轮不参与缓存，没有轮次号");
        assertEquals(0, view.report().total());
    }

    @Test
    @DisplayName("端点：库存查不动时抛 503，不伪装成「一切正常」")
    void endpointFailsLoudlyWhenStockUnavailable() {
        insertOrder("p1", 1, "STOCK");
        responder = deductNos -> Result.builder().code("500").message("boom").build();
        OrderReconcilerController controller = new OrderReconcilerController(reconciler(200, 20),
                new OrderReconcileRounds());

        ApiException error = assertThrows(ApiException.class, () -> controller.reconciler(null, null, true));

        assertEquals("503", error.getCode());
    }

    @Test
    @DisplayName("调度器：跑一轮成功记 lastTotal，失败记 failed 并排下一轮")
    void schedulerRunsAndRecordsFailure() {
        insertOrder("p1", 1, "STOCK");
        OrderReconciler reconciler = reconciler(200, 20);
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler, new OrderReconcileRounds(),
                Duration.ofHours(24), 500);

        OrderReconcileScheduler.RunResult success = scheduler.runOnce();
        assertTrue(success.success());
        assertFalse(success.skipped());
        assertEquals(0, success.total());
        assertNotNull(success.report());
        assertTrue(scheduler.nextRunEpochMilli() > System.currentTimeMillis());
        assertEquals(0, scheduler.lastTotal());

        responder = deductNos -> Result.builder().code("503").message("熔断").build();
        OrderReconcileScheduler.RunResult failure = scheduler.runOnce();
        assertFalse(failure.success());
        assertNull(failure.report());
        assertEquals(1.0, registry.get(OrderReconciler.FAILED_METRIC).counter().count());
        assertTrue(scheduler.nextRunEpochMilli() > System.currentTimeMillis(), "失败的一轮也要排下一轮");
    }

    @Test
    @DisplayName("调度器：已有一轮在跑时跳过，不并发问库存")
    void schedulerSkipsWhileRoundInFlight() throws InterruptedException {
        insertOrder("p1", 1, "STOCK");
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler(200, 20),
                new OrderReconcileRounds(), Duration.ofHours(24), 500);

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
        }, "order-reconcile-holder");
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        try {
            assertTrue(scheduler.inFlight());
            OrderReconcileScheduler.RunResult result = scheduler.runOnce();

            assertTrue(result.skipped());
            assertFalse(result.success());
            assertTrue(batches.isEmpty(), "跳过的一轮不能白问库存服务");
        } finally {
            release.countDown();
        }
        holder.join(5000);
        assertFalse(scheduler.inFlight());
    }

    @Test
    @DisplayName("调度器：间隔为 0 一律拒绝装配")
    void schedulerRejectsZeroInterval() {
        OrderReconciler reconciler = reconciler(200, 20);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new OrderReconcileScheduler(reconciler, new OrderReconcileRounds(), Duration.ZERO, 500))
                .getMessage()
                .contains("interval"));
    }

    @Test
    @DisplayName("调度器：跑成一轮就往缓存里记一条，带轮次号")
    void schedulerRecordsSuccessfulRound() {
        insertOrder("p1", 1, "STOCK");
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler(200, 20), rounds,
                Duration.ofHours(24), 500);

        scheduler.runOnce();

        OrderReconcileRound round = rounds.latest().orElseThrow();
        assertEquals(1, round.round());
        assertTrue(round.success());
        assertNull(round.failureMessage());
        assertNotNull(round.report(), "成功轮必须带着报告，值班要看的就是这个");
        assertEquals(0, round.report().total());
        assertNotNull(round.startedAt());
    }

    @Test
    @DisplayName("调度器：失败的轮次也留一条，原因为「没有结论」")
    void schedulerRecordsFailedRound() {
        insertOrder("p1", 1, "STOCK");
        responder = deductNos -> Result.builder().code("503").message("熔断").build();
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler(200, 20), rounds,
                Duration.ofHours(24), 500);

        scheduler.runOnce();

        OrderReconcileRound round = rounds.latest().orElseThrow();
        assertFalse(round.success());
        assertNull(round.report(), "没跑成就不该有报告——半份数据比没有数据更危险");
        assertTrue(round.failureMessage().contains("没有结论"), round.failureMessage());
    }

    @Test
    @DisplayName("调度器：被锁跳过的那次不写缓存（那不是一轮）")
    void schedulerSkipDoesNotRecord() throws InterruptedException {
        insertOrder("p1", 1, "STOCK");
        OrderReconcileRounds rounds = new OrderReconcileRounds();
        OrderReconcileScheduler scheduler = new OrderReconcileScheduler(reconciler(200, 20), rounds,
                Duration.ofHours(24), 500);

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
        }, "order-reconcile-holder-2");
        holder.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        try {
            assertTrue(scheduler.runOnce().skipped());
            assertEquals(0, rounds.size());
            assertTrue(rounds.latest().isEmpty(), "跳过不是一轮，缓存里不该多一条空记录");
        } finally {
            release.countDown();
        }
        holder.join(5000);
    }

    private OrderReconciler reconciler(int batchSize, int maxMismatch) {
        return new OrderReconciler(new OrderReconcileRepository(jdbcTemplate), stockClient(),
                new ObjectMapper(), registry, batchSize, maxMismatch);
    }

    /**
     * 库存服务桩：把收到的号分批记下来，再交给 {@link #responder} 决定回什么。
     */
    private StockFeignClient stockClient() {
        return new StockFeignClient() {
            @Override
            public Result deduct(StockDeductCommand command) {
                throw new UnsupportedOperationException("对账不该调用扣减");
            }

            @Override
            public Result queryDeducts(StockDeductQueryCommand command) {
                List<String> deductNos = command.deductNos();
                batches.add(List.copyOf(deductNos));
                return responder.apply(deductNos);
            }
        };
    }

    /**
     * 造「查到了但没记账」的一批结果，配合 {@link #ok} 用。
     */
    private static List<Map<String, Object>> deducted(List<String> deductNos) {
        List<Map<String, Object>> items = new ArrayList<>(deductNos.size());
        for (String deductNo : deductNos) {
            items.add(item(deductNo, "p" + deductNo, 1, true));
        }
        return items;
    }

    private static Map<String, Object> item(String deductNo, String commodityCode, int count, boolean ledgered) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("deductNo", deductNo);
        item.put("commodityCode", commodityCode);
        item.put("count", count);
        item.put("ledgered", ledgered);
        return item;
    }

    /**
     * 模拟 Feign 反序列化后的 Result：{@code data} 是 Map 而不是 record。
     */
    private static Result ok(List<Map<String, Object>> items) {
        Map<String, Object> data = new HashMap<>();
        data.put("items", items);
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(data).build();
    }

    private void insertOrder(String commodityCode, int count, String kind) {
        jdbcTemplate.update("INSERT INTO order_tbl(user_id, commodity_code, count, money, kind) VALUES (?, ?, ?, ?, ?)",
                "U000001", commodityCode, count, count * 5, kind);
    }

    private static void initSchema() {
        String schema = readScript("docs/sql/order.sql");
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
            throw new IllegalStateException("初始化订单表失败", e);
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
