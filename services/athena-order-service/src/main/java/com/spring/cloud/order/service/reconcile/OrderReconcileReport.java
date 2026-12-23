package com.spring.cloud.order.service.reconcile;

import java.time.ZonedDateTime;
import java.util.List;

/**
 * 一次履约对账的结果。
 *
 * <p>三类明细只报不动；{@code unclassified} 是加 {@code kind} 列之前的历史单数——
 * 这些单判不了，只报个数，不混进任何一类。</p>
 *
 * @param checkedAt     本轮时间
 * @param fromId        本轮扫到的最小订单 id；一笔都没扫到时为 {@code null}
 * @param toId          本轮扫到的最大订单 id；一笔都没扫到时为 {@code null}
 * @param scanned       本轮扫了多少笔订单（含 POINT 与历史单）
 * @param maxMismatch   每类最多返回几条
 * @param unclassified  {@code kind} 为空的历史单数（同一 id 上界内）
 * @param total         三类明细合计
 * @param missingDeduct 订单在、库存说没扣
 * @param countMismatch 两边都在但数量不同
 * @param notLedgered   扣了但库存侧账本没记
 */
public record OrderReconcileReport(ZonedDateTime checkedAt, Integer fromId, Integer toId, int scanned,
                                   int maxMismatch, int unclassified, int total,
                                   List<MissingDeduct> missingDeduct,
                                   List<CountMismatch> countMismatch,
                                   List<NotLedgered> notLedgered) {

    /**
     * 订单落了但库存没扣——超卖风险，最严重的一类。
     *
     * @param orderId       订单主键
     * @param deductNo      期望的幂等键（{@code order-<id>}）
     * @param commodityCode 商品编码
     * @param count         订单数量
     */
    public record MissingDeduct(int orderId, String deductNo, String commodityCode, int count) {
    }

    /**
     * 扣了，但扣的不是这个数。
     *
     * @param orderId    订单主键
     * @param deductNo   幂等键
     * @param orderCount 订单数量
     * @param stockCount 库存侧记录的扣减数量
     */
    public record CountMismatch(int orderId, String deductNo, int orderCount, int stockCount) {
    }

    /**
     * 扣了，但库存侧账本没有对应的 {@code OUT}（账本自证从这笔单断掉）。
     *
     * @param orderId       订单主键
     * @param deductNo      幂等键
     * @param commodityCode 商品编码
     * @param count         扣减数量
     */
    public record NotLedgered(int orderId, String deductNo, String commodityCode, int count) {
    }
}
