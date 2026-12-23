package com.spring.cloud.order.service.reconcile;

import com.spring.cloud.common.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 履约对账体检端点。
 *
 * <p>只读、幂等、随时可跑：不依赖 {@code athena.order.reconcile.enabled}。跑一轮会同时更新
 * Prometheus 指标，「点了一次端点」与「定时器跑了一轮」在指标上等价。</p>
 *
 * <p>库存服务查不动时返回 503 而不是空报告——空报告会被当成「一切正常」，
 * 而这一轮其实什么都没查（见 order-fulfillment-reconcile.md 第 7 节）。</p>
 */
@Slf4j
@RestController
@RequestMapping("order")
public class OrderReconcilerController {

    private final OrderReconciler reconciler;

    public OrderReconcilerController(OrderReconciler reconciler) {
        this.reconciler = reconciler;
    }

    /**
     * 跑一轮对账并返回明细。
     *
     * @param limit 扫多少笔订单，缺省用 {@code athena.order.reconcile.limit}
     * @param maxId 从哪个 id 往下扫，缺省用当前最大 id
     * @return 三类不一致的条数与明细，{@code total} 为合计；全对时为 0
     */
    @GetMapping(path = "/reconciler")
    public Result reconciler(@RequestParam(required = false) Integer limit,
                             @RequestParam(name = "maxId", required = false) Integer maxId) {
        log.debug("OrderReconcilerController reconciler ...... limit={}, maxId={}", limit, maxId);
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(reconciler.reconcileOnce(limit, maxId)).build();
    }
}
