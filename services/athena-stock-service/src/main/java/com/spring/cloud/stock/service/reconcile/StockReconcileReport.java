package com.spring.cloud.stock.service.reconcile;

import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.List;

/**
 * 一轮对账的结果：八类不一致各带明细，不是只给条数——运维拿到 {@code commodityCode}
 * 或账本 {@code id} 才能往下查。
 *
 * @param checkedAt             这一轮开始的时间
 * @param maxMismatch           每条检查的截断上限（超出的下一轮还能查出来）
 * @param balanceMismatches     账实不符：余额与账本末笔快照对不上
 * @param brokenLinks           账链断裂：本笔快照 <> 上一笔快照 + 本笔变动
 * @param deductsWithoutLedger  扣减有记录但没有对应账
 * @param missingLedger         有库存但从未记账
 * @param orphanLedger          有账没货：账本有、商品行没了（按商品聚合）
 * @param adjustsWithoutLedger  调整凭据有、账本里没有对应那一笔（见 stock-adjust-ledger-recon.md）
 * @param orphanAdjustLedger    账本有 {@code ADJUST} 行、凭据表里找不到（同上）
 * @param adjustMismatches      两边都在，但商品 / delta / balance_after 有一样不一样（同上）
 * @param total                 八类合计
 */
public record StockReconcileReport(ZonedDateTime checkedAt, int maxMismatch,
                                   List<BalanceMismatch> balanceMismatches,
                                   List<BrokenLink> brokenLinks,
                                   List<DeductWithoutLedger> deductsWithoutLedger,
                                   List<MissingLedger> missingLedger,
                                   List<OrphanLedger> orphanLedger,
                                   List<AdjustWithoutLedger> adjustsWithoutLedger,
                                   List<OrphanAdjustLedger> orphanAdjustLedger,
                                   List<AdjustMismatch> adjustMismatches,
                                   int total) {

    /**
     * 账实不符或账链断裂里「余额差」的载体。
     *
     * @param commodityCode 商品编码
     * @param balance       实际库存
     * @param ledgerBalance 账本说的库存
     * @param diff          实际 - 账本：正数是「账上说没这么多」，负数是「账上比实际多」
     */
    public record BalanceMismatch(String commodityCode, int balance, int ledgerBalance, int diff) {
    }

    /**
     * 账链断裂。
     *
     * @param commodityCode 商品编码
     * @param id            出问题的那一行（点进去就是它）
     * @param delta         本笔变动
     * @param balanceAfter  本笔记录的余额快照
     * @param prevBalance   上一笔的余额快照
     * @param diff          {@code balanceAfter - (prevBalance + delta)}
     */
    public record BrokenLink(String commodityCode, long id, int delta, int balanceAfter, int prevBalance,
                             int diff) {
    }

    /**
     * 扣减有记录但没有对应账。
     *
     * @param deductNo      幂等键
     * @param commodityCode 商品编码
     * @param count         这次扣了多少
     */
    public record DeductWithoutLedger(String deductNo, String commodityCode, int count) {
    }

    /**
     * 有库存但从未记账。
     *
     * @param commodityCode 商品编码
     * @param balance       当前库存
     */
    public record MissingLedger(String commodityCode, int balance) {
    }

    /**
     * 有账没货：账本有记录、{@code stock_tbl} 里没有这个商品。一个商品一项，不是一笔账一项。
     *
     * @param commodityCode 商品编码
     * @param ledgerRows    这个商品留在账本里的行数
     * @param lastId        最新那一笔账的 id（手工核对的入口）
     */
    public record OrphanLedger(String commodityCode, int ledgerRows, long lastId) {
    }

    /**
     * 调整凭据有、账本里没有 {@code adjust-<adjustNo>} 那一笔。
     *
     * <p>只查账本覆盖得到的区间（下界是账本最早一行的 {@code created_at}）：更早的凭据，
     * 它的账本行已经被归档删掉，那是设计如此，报了就是假警。</p>
     *
     * @param adjustNo      盘点单号（幂等键）
     * @param commodityCode 商品编码
     * @param delta         凭据上记的变动
     * @param createdAt     凭据时间，库里的本地时间，未做时区换算
     */
    public record AdjustWithoutLedger(String adjustNo, String commodityCode, int delta,
                                      LocalDateTime createdAt) {
    }

    /**
     * 账本有 {@code ADJUST} 行、凭据表里找不到它。
     *
     * <p>凭据归档窗口（365d）比账本（180d）长，正常情况下账本行还在时凭据必然还在，
     * 所以这一条不设下界；报出来基本就是有人删了凭据，或者那一行 {@code ref_no} 来路不明。</p>
     *
     * @param refNo         账本的来源单号，形如 {@code adjust-<adjustNo>}
     * @param commodityCode 商品编码
     * @param ledgerId      账本主键（点进去就是它）
     * @param createdAt     账本行时间，库里的本地时间，未做时区换算
     */
    public record OrphanAdjustLedger(String refNo, String commodityCode, long ledgerId,
                                     LocalDateTime createdAt) {
    }

    /**
     * 凭据与账本配对上了，但三个业务字段有一项不一样。
     *
     * @param adjustNo          盘点单号
     * @param adjustCommodity   凭据上的商品
     * @param ledgerCommodity   账本上的商品
     * @param adjustDelta       凭据上的变动
     * @param ledgerDelta       账本上的变动
     * @param adjustBalance     凭据上的调整后余额
     * @param ledgerBalance     账本上的余额快照
     */
    public record AdjustMismatch(String adjustNo, String adjustCommodity, String ledgerCommodity,
                                 int adjustDelta, int ledgerDelta, int adjustBalance, int ledgerBalance) {
    }
}
