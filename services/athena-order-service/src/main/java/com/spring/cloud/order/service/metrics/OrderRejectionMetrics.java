package com.spring.cloud.order.service.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 下单拒绝原因计数：{@code athena.order.request.rejected{reason=<闭集>}}。
 *
 * <p>HTTP 状态码只有 400/409/503 三个，而拒绝来源有九种；按 reason 分开之后，
 * 才能回答「是不是某个客户端一直在发错 requestNo」，而不是只看「400 变多了」。</p>
 *
 * <p>reason 必须是这里声明的常量：它由代码在抛出点显式指定，和 {@code ApiException} 文案解耦——
 * 文案里带字段值与长度，当标签就是无界基数。</p>
 */
@Component
public class OrderRejectionMetrics {

    /**
     * 指标名，Prometheus 里是 {@code athena_order_request_rejected_total}。
     */
    public static final String NAME = "athena.order.request.rejected";

    /**
     * 请求体为空。
     */
    public static final String INVALID_BODY = "invalid-body";

    /**
     * 幂等键缺失或超长。
     */
    public static final String INVALID_REQUEST_NO = "invalid-request-no";

    /**
     * 用户标识缺失或超长。
     */
    public static final String INVALID_USER = "invalid-user";

    /**
     * 商品编码缺失或超长。
     */
    public static final String INVALID_COMMODITY = "invalid-commodity";

    /**
     * 数量不是正整数。
     */
    public static final String INVALID_COUNT = "invalid-count";

    /**
     * 同一 requestNo 正在处理（幂等记录还没回填 orderId）。
     */
    public static final String IN_FLIGHT_CONFLICT = "in-flight-conflict";

    /**
     * 同一个 requestNo 之前下的是另一笔（用户、商品或数量不同）：客户端把幂等键复用了。
     *
     * <p>与 {@link #IN_FLIGHT_CONFLICT} 分开：那个是并发、稍后重试就能成；这个是调用方 bug，
     * 换一个 requestNo 才有意义。</p>
     */
    public static final String REQUEST_NO_REUSED = "request-no-reused";

    /**
     * 库存不足：业务结果，补货后同一个 requestNo 还能重试。
     */
    public static final String STOCK_INSUFFICIENT = "stock-insufficient";

    /**
     * 下游不可用：熔断、超时或 5xx。
     */
    public static final String DOWNSTREAM_UNAVAILABLE = "downstream-unavailable";

    private final MeterRegistry registry;

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public OrderRejectionMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 记录一次拒绝，{@code reason} 取本类的常量。
     */
    public void record(String reason) {
        counters.computeIfAbsent(reason, key -> Counter.builder(NAME)
                .tag("reason", key)
                .description("下单被拒绝的次数，按原因分")
                .register(registry))
                .increment();
    }
}
