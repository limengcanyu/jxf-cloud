package com.spring.cloud.point.service.reconcile;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;

/**
 * 积分对账：比对余额与流水合计、余额与批次合计，外加孤儿流水，只报告不修复。
 *
 * <p>不自动修复的理由写在 {@code docs/design/point-reconcile.md} 第 2 节：不一致时无法判断该信谁，
 * 自动重算会把人工调账抹掉，而且没有审计留痕。
 */
@Slf4j
public class PointReconciler {

    /**
     * 累计发现的不一致条数。
     */
    public static final String MISMATCH_METRIC = "athena.point.reconcile.mismatch";

    /**
     * 最近一轮的不一致条数，告警看它。
     */
    public static final String LAST_MISMATCH_METRIC = "athena.point.reconcile.last.mismatch";

    private final PointReconcileRepository repository;

    private final int maxMismatch;

    private final Counter mismatchCounter;

    private final AtomicInteger lastMismatch = new AtomicInteger();

    public PointReconciler(PointReconcileRepository repository, MeterRegistry meterRegistry, int maxMismatch) {
        if (maxMismatch <= 0) {
            throw new IllegalArgumentException("athena.point.reconcile.max-mismatch 必须大于 0：" + maxMismatch);
        }
        this.repository = repository;
        this.maxMismatch = maxMismatch;
        this.mismatchCounter = Counter.builder(MISMATCH_METRIC)
                .description("积分对账累计发现的不一致条数")
                .register(meterRegistry);
        // 不带 pointCode 标签：账户 id 基数不可控，打标签会把 Prometheus 打爆，具体账户只进日志
        Gauge.builder(LAST_MISMATCH_METRIC, lastMismatch, AtomicInteger::doubleValue)
                .description("积分对账最近一轮发现的不一致条数")
                .register(meterRegistry);
    }

    /**
     * 跑一轮对账。只读，多实例并发跑结果一致，只是日志重复。
     */
    public ReconcileResult reconcileOnce() {
        List<BalanceMismatch> balanceMismatches = repository.findBalanceMismatches(maxMismatch);
        List<BalanceMismatch> orphanFlows = repository.findOrphanFlows(maxMismatch);
        List<LotMismatch> lotMismatches = repository.findLotMismatches(maxMismatch);

        for (BalanceMismatch mismatch : balanceMismatches) {
            log.error("积分余额与流水不一致：pointCode={}, balance={}, flowTotal={}, diff={}",
                    mismatch.pointCode(), mismatch.balance(), mismatch.flowTotal(), mismatch.diff());
        }
        for (BalanceMismatch orphan : orphanFlows) {
            log.error("积分流水找不到账户行：pointCode={}, flowTotal={}, diff={}",
                    orphan.pointCode(), orphan.flowTotal(), orphan.diff());
        }
        for (LotMismatch lot : lotMismatches) {
            log.error("积分余额与批次合计不一致：pointCode={}, balance={}, lotTotal={}, diff={}",
                    lot.pointCode(), lot.balance(), lot.lotTotal(), lot.diff());
        }

        int total = balanceMismatches.size() + orphanFlows.size() + lotMismatches.size();
        mismatchCounter.increment(total);
        lastMismatch.set(total);
        if (total == 0) {
            log.info("积分对账通过：未发现不一致");
        } else {
            log.warn("积分对账发现 {} 条不一致：余额对流水 {} 条，缺账户行 {} 条，余额对批次 {} 条", total,
                    balanceMismatches.size(), orphanFlows.size(), lotMismatches.size());
        }
        return new ReconcileResult(balanceMismatches.size(), orphanFlows.size(), lotMismatches.size());
    }

    /**
     * 一轮对账的结果。
     *
     * @param balanceMismatches 余额与流水合计不符的账户数
     * @param orphanFlows       有流水但账户行不存在的账户数
     * @param lotMismatches     余额与批次剩余合计不符的账户数
     */
    public record ReconcileResult(int balanceMismatches, int orphanFlows, int lotMismatches) {

        public int total() {
            return balanceMismatches + orphanFlows + lotMismatches;
        }
    }
}
