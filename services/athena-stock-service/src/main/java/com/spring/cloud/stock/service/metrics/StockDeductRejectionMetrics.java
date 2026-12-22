package com.spring.cloud.stock.service.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 库存扣减拒绝原因计数：{@code athena.stock.deduct.rejected{reason=<闭集>}}。
 *
 * <p>扣减失败只有 400/404/409 三个状态码，而原因有七种；分开之后才能回答
 * 「是调用方参数错了，还是真没货」，而不是只看「失败率涨了」。</p>
 *
 * <p>reason 必须是这里声明的常量：{@code ApiException} 的文案里带当前库存与字段长度，
 * 拿文案当标签就是无界基数。</p>
 */
@Component
public class StockDeductRejectionMetrics {

    /**
     * 指标名，Prometheus 里是 {@code athena_stock_deduct_rejected_total}。
     */
    public static final String NAME = "athena.stock.deduct.rejected";

    /**
     * 请求体为空。
     */
    public static final String INVALID_BODY = "invalid-body";

    /**
     * 幂等键缺失或超长。
     */
    public static final String INVALID_DEDUCT_NO = "invalid-deduct-no";

    /**
     * 商品编码缺失或超长。
     */
    public static final String INVALID_COMMODITY_CODE = "invalid-commodity-code";

    /**
     * 数量不是正整数，或超过单次上限。
     */
    public static final String INVALID_COUNT = "invalid-count";

    /**
     * 商品不存在（没有库存记录）。
     */
    public static final String NOT_FOUND = "not-found";

    /**
     * 同一个 deductNo 之前扣的是另一笔（商品或数量不同）：调用方把幂等键复用了。
     *
     * <p>不是 {@link #INSUFFICIENT}：那个补货就能成；这个换键才有意义。</p>
     */
    public static final String DEDUCT_NO_REUSED = "deduct-no-reused";

    /**
     * 库存不足：业务结果，补货后同一个 deductNo 还能重试。
     */
    public static final String INSUFFICIENT = "insufficient";

    private final MeterRegistry registry;

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public StockDeductRejectionMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 记录一次拒绝，{@code reason} 取本类的常量。
     */
    public void record(String reason) {
        counters.computeIfAbsent(reason, key -> Counter.builder(NAME)
                .tag("reason", key)
                .description("库存扣减被拒绝的次数，按原因分")
                .register(registry))
                .increment();
    }
}
