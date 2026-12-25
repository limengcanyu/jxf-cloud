package com.spring.cloud.stock.service.reconcile;

import com.spring.cloud.stock.service.reconcile.StockReconcileReport.AdjustMismatch;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.AdjustWithoutLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BalanceMismatch;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.BrokenLink;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.DeductWithoutLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.MissingLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.OrphanAdjustLedger;
import com.spring.cloud.stock.service.reconcile.StockReconcileReport.OrphanLedger;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;

/**
 * 库存对账：账实相符、账链连续、扣减有账、从未记账、有账没货、调整凭据有账、账有凭据、
 * 调整两边字段一致，八条，只报告不修复。
 *
 * <p>后三条见 {@code docs/design/stock-adjust-ledger-recon.md}：调整是唯一能把库存数从 A 改成 B
 * 而不留业务单据的动作，凭据丢了就没人能解释那次跳变。</p>
 *
 * <p>不自动修复的理由同积分对账（{@code docs/design/stock-ledger.md} 第 9 节）：不一致时
 * 无法判断该信谁，自动重算会把人工调整抹掉，而且没有审计留痕。</p>
 */
@Slf4j
public class StockReconciler {

    /**
     * 累计发现的不一致条数。
     */
    public static final String MISMATCH_METRIC = "athena.stock.reconcile.mismatch";

    /**
     * 最近一轮的不一致条数，告警看它。
     */
    public static final String LAST_MISMATCH_METRIC = "athena.stock.reconcile.last.mismatch";

    /**
     * 累计失败轮数，{@code AthenaStockReconcileFailed} 看它。
     *
     * <p>不带标签：失败原因可能是异常文本（表不存在、连接超时、SQL 错），拿它当标签等于把
     * series 基数交给报错信息；原因留在缓存与日志里（见 stock-reconcile-failed.md 第 3 节）。</p>
     */
    public static final String FAILED_METRIC = "athena.stock.reconcile.failed";

    private final StockReconcileRepository repository;

    private final int maxMismatch;

    private final Counter mismatchCounter;

    private final AtomicInteger lastMismatch = new AtomicInteger();

    private final Counter failedCounter;

    public StockReconciler(StockReconcileRepository repository, MeterRegistry meterRegistry, int maxMismatch) {
        if (maxMismatch <= 0) {
            throw new IllegalArgumentException("athena.stock.reconcile.max-mismatch 必须大于 0：" + maxMismatch);
        }
        this.repository = repository;
        this.maxMismatch = maxMismatch;
        this.mismatchCounter = Counter.builder(MISMATCH_METRIC)
                .description("库存对账累计发现的不一致条数")
                .register(meterRegistry);
        // 不带 commodityCode 标签：商品编码基数不可控，打标签会把 Prometheus 打爆，具体商品只进日志与端点
        Gauge.builder(LAST_MISMATCH_METRIC, lastMismatch, AtomicInteger::doubleValue)
                .description("库存对账最近一轮发现的不一致条数")
                .register(meterRegistry);
        this.failedCounter = Counter.builder(FAILED_METRIC)
                .description("库存对账累计失败轮数（不是「账都平」，是这一轮没查成）")
                .register(meterRegistry);
    }

    /**
     * 记一次失败轮。只有调度失败时调，端点现查不调——现查是人按的，不该点亮「连续失败」。
     */
    public void recordFailure() {
        failedCounter.increment();
    }

    /**
     * 跑一轮对账。只读，多实例并发跑结果一致，只是日志重复。
     */
    public StockReconcileReport reconcileOnce() {
        ZonedDateTime checkedAt = ZonedDateTime.now();
        List<BalanceMismatch> balanceMismatches = repository.findBalanceMismatches(maxMismatch);
        List<BrokenLink> brokenLinks = repository.findBrokenLinks(maxMismatch);
        List<DeductWithoutLedger> deductsWithoutLedger = repository.findDeductsWithoutLedger(maxMismatch);
        List<MissingLedger> missingLedger = repository.findMissingLedger(maxMismatch);
        List<OrphanLedger> orphanLedger = repository.findOrphanLedger(maxMismatch);
        List<AdjustWithoutLedger> adjustsWithoutLedger = repository.findAdjustsWithoutLedger(maxMismatch);
        List<OrphanAdjustLedger> orphanAdjustLedger = repository.findOrphanAdjustLedger(maxMismatch);
        List<AdjustMismatch> adjustMismatches = repository.findAdjustMismatches(maxMismatch);

        for (BalanceMismatch mismatch : balanceMismatches) {
            log.error("库存账实不符：commodityCode={}, balance={}, ledgerBalance={}, diff={}",
                    mismatch.commodityCode(), mismatch.balance(), mismatch.ledgerBalance(), mismatch.diff());
        }
        for (BrokenLink link : brokenLinks) {
            log.error("库存账链断裂：commodityCode={}, id={}, delta={}, balanceAfter={}, prevBalance={}, diff={}",
                    link.commodityCode(), link.id(), link.delta(), link.balanceAfter(), link.prevBalance(),
                    link.diff());
        }
        for (DeductWithoutLedger missing : deductsWithoutLedger) {
            log.error("库存扣减没有记账：deductNo={}, commodityCode={}, count={}",
                    missing.deductNo(), missing.commodityCode(), missing.count());
        }
        for (MissingLedger missing : missingLedger) {
            log.error("库存从未记账：commodityCode={}, balance={}", missing.commodityCode(), missing.balance());
        }
        for (OrphanLedger orphan : orphanLedger) {
            log.error("库存有账没货：commodityCode={}, ledgerRows={}, lastId={}", orphan.commodityCode(),
                    orphan.ledgerRows(), orphan.lastId());
        }
        for (AdjustWithoutLedger missing : adjustsWithoutLedger) {
            log.error("调整凭据没有记账：adjustNo={}, commodityCode={}, delta={}, createdAt={}",
                    missing.adjustNo(), missing.commodityCode(), missing.delta(), missing.createdAt());
        }
        for (OrphanAdjustLedger orphan : orphanAdjustLedger) {
            log.error("调整账本没有凭据：refNo={}, commodityCode={}, ledgerId={}, createdAt={}",
                    orphan.refNo(), orphan.commodityCode(), orphan.ledgerId(), orphan.createdAt());
        }
        for (AdjustMismatch mismatch : adjustMismatches) {
            log.error("调整凭据与账本不一致：adjustNo={}, 商品 {}→{}, delta {}→{}, balanceAfter {}→{}",
                    mismatch.adjustNo(), mismatch.adjustCommodity(), mismatch.ledgerCommodity(),
                    mismatch.adjustDelta(), mismatch.ledgerDelta(), mismatch.adjustBalance(),
                    mismatch.ledgerBalance());
        }

        int total = balanceMismatches.size() + brokenLinks.size() + deductsWithoutLedger.size()
                + missingLedger.size() + orphanLedger.size() + adjustsWithoutLedger.size()
                + orphanAdjustLedger.size() + adjustMismatches.size();
        mismatchCounter.increment(total);
        lastMismatch.set(total);
        if (total == 0) {
            log.info("库存对账通过：未发现不一致");
        } else {
            log.warn("库存对账发现 {} 条不一致：账实 {} 条，账链 {} 条，扣减无账 {} 条，从未记账 {} 条，"
                            + "有账没货 {} 条，调整无账 {} 条，账无凭据 {} 条，调整两边不一致 {} 条",
                    total, balanceMismatches.size(), brokenLinks.size(),
                    deductsWithoutLedger.size(), missingLedger.size(), orphanLedger.size(),
                    adjustsWithoutLedger.size(), orphanAdjustLedger.size(), adjustMismatches.size());
        }
        return new StockReconcileReport(checkedAt, maxMismatch, balanceMismatches, brokenLinks,
                deductsWithoutLedger, missingLedger, orphanLedger, adjustsWithoutLedger,
                orphanAdjustLedger, adjustMismatches, total);
    }
}
