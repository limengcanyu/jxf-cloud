package com.spring.cloud.stock.service.reconcile;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import java.time.ZonedDateTime;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 库存对账体检端点。
 *
 * <p>只读、幂等、随时可跑：不依赖 {@code athena.stock.reconcile.enabled}。</p>
 *
 * <p><b>默认读缓存</b>：{@code AthenaStockReconcileMismatch} 说的是「曾经有过」，而库存侧的证据会被
 * 改掉或删掉——账本归档会删掉账链断裂指向的那一行，人工补账会让「扣减无账」消失。所以默认回最近一轮
 * 调度记录；缓存还空着（定时器没装配的开发环境）就退回现查并标 {@code source=LIVE}。要现查显式加
 * {@code live=true}（见 stock-reconciler-last-round.md 第 5、6 节）。</p>
 *
 * <p>现查被锁跳过（正好有调度轮在跑）时不报错：回缓存那一轮并标 {@code CACHED}——值班要的是
 * 「现在有没有不一致」，手边刚跑或正在跑的那一轮足够回答。缓存也空才回 503。</p>
 */
@Slf4j
@RestController
@RequestMapping("stock")
public class StockReconcilerController {

    private final StockReconcileRunner runner;

    private final StockReconcileRounds rounds;

    public StockReconcilerController(StockReconcileRunner runner, StockReconcileRounds rounds) {
        this.runner = runner;
        this.rounds = rounds;
    }

    /**
     * 读最近一轮调度记录，或按 {@code live=true} 现查一轮。
     *
     * @param live {@code true} 表示现查；不给或 {@code false} 表示读缓存
     * @return 带来源（缓存 / 现查）与轮次时间的报告
     */
    @GetMapping(path = "/reconciler")
    public Result reconciler(@RequestParam(required = false) Boolean live) {
        log.debug("StockReconcilerController reconciler ...... live={}", live);
        if (Boolean.TRUE.equals(live)) {
            return ok(liveQuery());
        }
        Optional<StockReconcileRound> latest = rounds.latest();
        if (latest.isPresent()) {
            return ok(StockReconcileView.cached(latest.get(), ZonedDateTime.now()));
        }
        log.info("还没有跑过调度轮次，退回现查");
        return ok(liveQuery());
    }

    /**
     * 现查一轮。被另一轮挡下时退回缓存；表没建、库连不上这类异常原样抛出，不静默成一份空报告。
     */
    private StockReconcileView liveQuery() {
        StockReconcileRunner.RunResult result = runner.runLive();
        if (!result.skipped()) {
            return StockReconcileView.live(result.report(), result.durationMillis());
        }
        return rounds.latest()
                .map(round -> StockReconcileView.cached(round, ZonedDateTime.now()))
                .orElseThrow(() -> new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                        "另一轮库存对账正在跑，还没有可读的结论；稍后再试"));
    }

    private static Result ok(StockReconcileView view) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(view).build();
    }
}
