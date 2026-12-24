package com.spring.cloud.order.service.reconcile;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Optional;

/**
 * 履约对账体检端点。
 *
 * <p>只读、幂等、随时可跑：不依赖 {@code athena.order.reconcile.enabled}。</p>
 *
 * <p><b>默认读缓存</b>：告警（{@code AthenaOrderFulfillmentMismatch}）说的「曾经有过」与现查的
 * 「现在没有」可以同时为真，值班要的是前者。所以默认回最近一轮调度记录；缓存还空着（比如定时器
 * 没装配的开发环境）就退回现查，并标 {@code source=LIVE}。要现查必须显式 {@code live=true}
 * ——{@code limit}/{@code maxId} 只对现查有意义（见 reconcile-last-round.md 第 5、6 节）。</p>
 *
 * <p>现查时库存服务查不动仍返回 503——空报告会被当成「一切正常」；而缓存里是失败轮时返回 200，
 * 因为端点确实成功读到了「上一轮没跑成」这个事实，这两件事不一样。</p>
 */
@Slf4j
@RestController
@RequestMapping("order")
public class OrderReconcilerController {

    private final OrderReconciler reconciler;

    private final OrderReconcileRounds rounds;

    private final OrderReconcileSweep sweep;

    public OrderReconcilerController(OrderReconciler reconciler, OrderReconcileRounds rounds) {
        this(reconciler, rounds, null);
    }

    @Autowired
    public OrderReconcilerController(OrderReconciler reconciler, OrderReconcileRounds rounds,
                                     OrderReconcileSweep sweep) {
        this.reconciler = reconciler;
        this.rounds = rounds;
        this.sweep = sweep;
    }

    /**
     * 读最近一轮调度记录，或按 {@code live=true} 现查一轮。
     *
     * @param limit 现查时扫多少笔订单，缺省用 {@code athena.order.reconcile.limit}
     * @param maxId 现查时从哪个 id 往下扫，缺省用当前最大 id
     * @param live  {@code true} 表示现查；不给或 {@code false} 表示读缓存
     * @return 带来源（缓存 / 现查）与轮次时间的报告
     */
    @GetMapping(path = "/reconciler")
    public Result reconciler(@RequestParam(required = false) Integer limit,
                             @RequestParam(name = "maxId", required = false) Integer maxId,
                             @RequestParam(required = false) Boolean live) {
        log.debug("OrderReconcilerController reconciler ...... limit={}, maxId={}, live={}", limit, maxId, live);
        if (!Boolean.TRUE.equals(live) && (limit != null || maxId != null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST,
                    "limit/maxId 只对现查有意义：要按窗口现查请加 live=true");
        }
        if (Boolean.TRUE.equals(live)) {
            return ok(liveQuery(limit, maxId));
        }
        Optional<OrderReconcileRound> latest = rounds.latest();
        if (latest.isPresent()) {
            return ok(cachedView(latest.get()));
        }
        log.info("还没有跑过调度轮次，退回现查");
        return ok(liveQuery(limit, maxId));
    }

    private OrderReconcileView cachedView(OrderReconcileRound round) {
        if (sweep == null) {
            return OrderReconcileView.cached(round, ZonedDateTime.now(), null, null, null, null, null);
        }
        return OrderReconcileView.cached(round, ZonedDateTime.now(), sweep.fromId(), sweep.sweptSinceWrap(),
                sweep.roundsSinceWrap(), sweep.wraps(), sweep.lastLapAt());
    }

    private OrderReconcileView liveQuery(Integer limit, Integer maxId) {
        long start = System.nanoTime();
        OrderReconcileReport report = reconciler.reconcileOnce(limit, maxId);
        return OrderReconcileView.live(report, Duration.ofNanos(System.nanoTime() - start).toMillis());
    }

    private static Result ok(OrderReconcileView view) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(view).build();
    }
}
