package com.spring.cloud.stock.service.reconcile;

import com.spring.cloud.common.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 库存对账体检端点。
 *
 * <p>只读、幂等、随时可跑：不依赖 {@code athena.stock.reconcile.enabled}——定时器关着时
 * 手工跑一轮正是排查时的常态。跑一轮会同时更新 Prometheus 指标，所以「点了一次端点」
 * 和「定时器跑了一轮」在指标上等价。</p>
 */
@Slf4j
@RestController
@RequestMapping("stock")
public class StockReconcilerController {

    private final StockReconciler reconciler;

    public StockReconcilerController(StockReconciler reconciler) {
        this.reconciler = reconciler;
    }

    /**
     * 跑一轮对账并返回明细。
     *
     * @return 四类不一致的条数与明细，{@code total} 为合计；全对时为 0
     */
    @GetMapping(path = "/reconciler")
    public Result reconciler() {
        log.debug("StockReconcilerController reconciler ......");
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(reconciler.reconcileOnce()).build();
    }
}
