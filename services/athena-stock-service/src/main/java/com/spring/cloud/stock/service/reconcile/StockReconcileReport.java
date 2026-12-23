package com.spring.cloud.stock.service.reconcile;

import java.time.ZonedDateTime;
import java.util.List;

/**
 * 一轮对账的结果：四类不一致各带明细，不是只给条数——运维拿到 {@code commodityCode}
 * 或账本 {@code id} 才能往下查。
 *
 * @param checkedAt             这一轮开始的时间
 * @param maxMismatch           每条检查的截断上限（超出的下一轮还能查出来）
 * @param balanceMismatches     账实不符：余额与账本末笔快照对不上
 * @param brokenLinks           账链断裂：本笔快照 <> 上一笔快照 + 本笔变动
 * @param deductsWithoutLedger  扣减有记录但没有对应账
 * @param missingLedger         有库存但从未记账
 * @param total                 四类合计
 */
public record StockReconcileReport(ZonedDateTime checkedAt, int maxMismatch,
                                   List<BalanceMismatch> balanceMismatches,
                                   List<BrokenLink> brokenLinks,
                                   List<DeductWithoutLedger> deductsWithoutLedger,
                                   List<MissingLedger> missingLedger,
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
}
