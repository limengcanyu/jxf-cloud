package com.spring.cloud.order.service.reconcile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.feign.StockFeignClient;
import com.spring.cloud.order.service.feign.dto.StockDeductQueryCommand;
import com.spring.cloud.order.service.feign.dto.StockDeductQueryView;
import com.spring.cloud.order.service.reconcile.OrderReconcileReport.CountMismatch;
import com.spring.cloud.order.service.reconcile.OrderReconcileReport.MissingDeduct;
import com.spring.cloud.order.service.reconcile.OrderReconcileReport.NotLedgered;
import com.spring.cloud.order.service.reconcile.OrderReconcileRepository.OrderRow;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 订单侧履约对账：订单落了、库存扣了没有、扣得对不对。
 *
 * <p>必须是订单侧发起——{@code order_tbl} 与 {@code stock_deduct} 在两个库，join 不了；
 * 「我的单有没有被履约」本来就是订单自己的问题（见 order-fulfillment-reconcile.md 第 2 节）。</p>
 *
 * <p><b>查不动就是没结论</b>：库存服务降级、超时、返回非 0 时整轮抛出去，由调度记失败，
 * 不产出一条「缺扣」结论。熔断打开的那一分钟把所有单报成超卖风险，值班被叫起来发现是假的，
 * 下次真出事就没人信了。</p>
 */
@Slf4j
public class OrderReconciler {

    /**
     * 累计发现的不一致条数（按检查项分标签）。
     */
    public static final String MISMATCH_METRIC = "athena.order.reconcile.mismatch";

    /**
     * 最近一轮的不一致条数，告警看它。
     */
    public static final String LAST_MISMATCH_METRIC = "athena.order.reconcile.last.mismatch";

    /**
     * 对账失败轮数。失败也要计数，否则「查不动」在监控上跟「一切正常」长得一样。
     */
    public static final String FAILED_METRIC = "athena.order.reconcile.failed";

    /**
     * 检查项标签值。
     */
    public static final String CHECK_MISSING = "missing-deduct";

    /**
     * 检查项标签值。
     */
    public static final String CHECK_COUNT = "count-mismatch";

    /**
     * 检查项标签值。
     */
    public static final String CHECK_NOT_LEDGERED = "not-ledgered";

    /**
     * 单轮扫多少笔订单的上限，防手滑写成十万把库存服务打满。
     */
    static final int MAX_LIMIT = 2000;

    /**
     * 端点没给 {@code limit} 时扫多少笔订单。
     */
    private static final int DEFAULT_PAGE = 500;

    static final String KIND_STOCK = "STOCK";

    /**
     * 幂等键前缀，与 {@code OrderServiceImpl#orderDeductNo} 同一个约定。
     * 包级可见：{@link OrderDeductChecker} 要用同一个前缀拼号。
     */
    static final String DEDUCT_NO_PREFIX = "order-";

    private final OrderReconcileRepository repository;

    private final StockFeignClient stockFeignClient;

    private final ObjectMapper objectMapper;

    private final int batchSize;

    private final int maxMismatch;

    private final Counter missingCounter;

    private final Counter countCounter;

    private final Counter notLedgeredCounter;

    private final Counter failedCounter;

    private final AtomicInteger lastMismatch = new AtomicInteger();

    public OrderReconciler(OrderReconcileRepository repository, StockFeignClient stockFeignClient,
                           ObjectMapper objectMapper, MeterRegistry meterRegistry,
                           int batchSize, int maxMismatch) {
        if (batchSize <= 0 || batchSize > 200) {
            throw new IllegalArgumentException(
                    "athena.order.reconcile.batch-size 必须在 1~200 之间（库存侧单批上限）：" + batchSize);
        }
        if (maxMismatch <= 0) {
            throw new IllegalArgumentException("athena.order.reconcile.max-mismatch 必须大于 0：" + maxMismatch);
        }
        this.repository = repository;
        this.stockFeignClient = stockFeignClient;
        this.objectMapper = objectMapper;
        this.batchSize = batchSize;
        this.maxMismatch = maxMismatch;
        this.missingCounter = counter(meterRegistry, CHECK_MISSING, "订单落了但库存没扣");
        this.countCounter = counter(meterRegistry, CHECK_COUNT, "订单与扣减数量不同");
        this.notLedgeredCounter = counter(meterRegistry, CHECK_NOT_LEDGERED, "扣了但账本没记");
        this.failedCounter = Counter.builder(FAILED_METRIC)
                .description("订单履约对账失败轮数")
                .register(meterRegistry);
        Gauge.builder(LAST_MISMATCH_METRIC, lastMismatch, AtomicInteger::doubleValue)
                .description("订单履约对账最近一轮发现的不一致条数")
                .register(meterRegistry);
    }

    /**
     * 跑一轮。{@code limit} 与 {@code maxId} 由调用方给（端点可覆盖），null 时用默认值。
     *
     * @throws ApiException 库存服务查不动时抛 503——本轮没有结论
     */
    public OrderReconcileReport reconcileOnce(Integer limit, Integer maxId) {
        int pageLimit = limit == null ? DEFAULT_PAGE : Math.max(1, Math.min(limit, MAX_LIMIT));
        Integer upper = maxId != null ? maxId : repository.findMaxId();
        if (upper == null) {
            return finish(ZonedDateTime.now(), null, null, 0, 0, List.of(), List.of(), List.of());
        }
        List<OrderRow> orders = repository.findOrders(upper, pageLimit);
        int unclassified = repository.countUnclassified(upper);

        List<OrderRow> stockOrders = new ArrayList<>();
        for (OrderRow order : orders) {
            if (KIND_STOCK.equals(order.kind())) {
                stockOrders.add(order);
            }
        }
        Map<String, StockDeductQueryView.Item> found = queryInBatches(stockOrders);

        List<MissingDeduct> missing = new ArrayList<>();
        List<CountMismatch> countMismatch = new ArrayList<>();
        List<NotLedgered> notLedgered = new ArrayList<>();
        for (OrderRow order : stockOrders) {
            String deductNo = DEDUCT_NO_PREFIX + order.id();
            StockDeductQueryView.Item item = found.get(deductNo);
            if (item == null) {
                missing.add(new MissingDeduct(order.id(), deductNo, order.commodityCode(), order.count()));
                continue;
            }
            Integer stockCount = item.count();
            if (stockCount == null || stockCount != order.count()) {
                countMismatch.add(new CountMismatch(order.id(), deductNo, order.count(),
                        stockCount == null ? 0 : stockCount));
            }
            if (!item.ledgered()) {
                notLedgered.add(new NotLedgered(order.id(), deductNo, order.commodityCode(),
                        stockCount == null ? order.count() : stockCount));
            }
        }

        int fromId = orders.isEmpty() ? 0 : orders.get(orders.size() - 1).id();
        int toId = orders.isEmpty() ? 0 : orders.get(0).id();
        return finish(ZonedDateTime.now(), orders.isEmpty() ? null : fromId, orders.isEmpty() ? null : toId,
                orders.size(), unclassified, missing, countMismatch, notLedgered);
    }

    /**
     * 记录一轮失败（调度器在 {@link #reconcileOnce} 抛异常时调）。
     */
    public void recordFailure() {
        failedCounter.increment();
    }

    /**
     * 按批问库存服务。任一批失败就整轮失败——半份数据比没有数据更危险。
     */
    private Map<String, StockDeductQueryView.Item> queryInBatches(List<OrderRow> stockOrders) {
        Map<String, StockDeductQueryView.Item> found = new HashMap<>();
        for (int from = 0; from < stockOrders.size(); from += batchSize) {
            int to = Math.min(from + batchSize, stockOrders.size());
            List<String> deductNos = new ArrayList<>(to - from);
            for (int i = from; i < to; i++) {
                deductNos.add(DEDUCT_NO_PREFIX + stockOrders.get(i).id());
            }
            Result result = stockFeignClient.queryDeducts(new StockDeductQueryCommand(deductNos));
            if (result == null || !Result.SUCCESS_CODE.equals(result.getCode())) {
                String code = result == null ? "null" : result.getCode();
                String message = result == null ? "无响应" : result.getMessage();
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                        "库存服务查不动（code=" + code + "，message=" + message + "），本轮对账没有结论");
            }
            StockDeductQueryView view = objectMapper.convertValue(result.getData(), StockDeductQueryView.class);
            if (view != null && view.items() != null) {
                for (StockDeductQueryView.Item item : view.items()) {
                    found.put(item.deductNo(), item);
                }
            }
        }
        return found;
    }

    /**
     * 截断、记指标、打日志，组装结果。
     */
    private OrderReconcileReport finish(ZonedDateTime checkedAt, Integer fromId, Integer toId, int scanned,
                                        int unclassified, List<MissingDeduct> missing,
                                        List<CountMismatch> countMismatch, List<NotLedgered> notLedgered) {
        int missingTotal = missing.size();
        int countTotal = countMismatch.size();
        int ledgerTotal = notLedgered.size();
        List<MissingDeduct> missingView = truncate(missing);
        List<CountMismatch> countView = truncate(countMismatch);
        List<NotLedgered> ledgerView = truncate(notLedgered);

        missingCounter.increment(missingTotal);
        countCounter.increment(countTotal);
        notLedgeredCounter.increment(ledgerTotal);
        int total = missingTotal + countTotal + ledgerTotal;
        lastMismatch.set(total);

        for (MissingDeduct item : missingView) {
            log.error("订单没有扣库存：orderId={}, deductNo={}, commodityCode={}, count={}", item.orderId(),
                    item.deductNo(), item.commodityCode(), item.count());
        }
        for (CountMismatch item : countView) {
            log.error("订单与扣减数量不同：orderId={}, deductNo={}, orderCount={}, stockCount={}", item.orderId(),
                    item.deductNo(), item.orderCount(), item.stockCount());
        }
        for (NotLedgered item : ledgerView) {
            log.error("库存扣了但账本没记：orderId={}, deductNo={}, commodityCode={}, count={}", item.orderId(),
                    item.deductNo(), item.commodityCode(), item.count());
        }
        if (total == 0) {
            log.info("订单履约对账通过：扫了 {} 笔订单，未发现不一致（历史单 {} 笔不判定）", scanned, unclassified);
        } else {
            log.warn("订单履约对账发现 {} 条不一致：缺扣 {} 条，数量不符 {} 条，未记账 {} 条（历史单 {} 笔不判定）",
                    total, missingTotal, countTotal, ledgerTotal, unclassified);
        }
        return new OrderReconcileReport(checkedAt, fromId, toId, scanned, maxMismatch, unclassified, total,
                missingView, countView, ledgerView);
    }

    private <T> List<T> truncate(List<T> items) {
        return items.size() <= maxMismatch ? List.copyOf(items) : List.copyOf(items.subList(0, maxMismatch));
    }

    private static Counter counter(MeterRegistry registry, String check, String description) {
        return Counter.builder(MISMATCH_METRIC)
                .tag("check", check)
                .description(description)
                .register(registry);
    }
}
