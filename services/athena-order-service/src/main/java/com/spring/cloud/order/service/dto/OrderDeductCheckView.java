package com.spring.cloud.order.service.dto;

import java.time.ZonedDateTime;

/**
 * 一张单的扣减结论。
 *
 * <p>{@code status} 是闭集，按「越靠前越根本」的优先级压成一个值：连扣都没扣，再说数量不对没有意义
 * （见 {@code docs/design/order-deduct-check.md} 第 3 节）。</p>
 *
 * <p>{@code stockCount} 与 {@code ledgered} 在 {@link Status#NOT_STOCK_ORDER}、
 * {@link Status#UNKNOWN_KIND} 下是 {@code null}：没问库存就是没问，不填 0。</p>
 *
 * @param orderId       订单主键
 * @param deductNo      期望的幂等键（{@code order-<id>}）
 * @param commodityCode 订单上的商品编码
 * @param orderCount    订单数量
 * @param status        结论
 * @param stockCount    库存侧记的数量；没问或没这个号时为 {@code null}
 * @param ledgered      库存侧说账本记了没有；没问或没这个号时为 {@code null}
 * @param checkedAt     这次查询发生的时刻（不是下单时刻）
 * @author rock
 * @since 2026-12-24
 */
public record OrderDeductCheckView(
        int orderId,
        String deductNo,
        String commodityCode,
        int orderCount,
        Status status,
        Integer stockCount,
        Boolean ledgered,
        ZonedDateTime checkedAt) {

    /**
     * 扣减结论。序列化成常量名。
     */
    public enum Status {

        /**
         * 有这一号、数量对、账本也记了。
         */
        DEDUCTED,

        /**
         * 订单落了，库存侧没这一号。
         */
        MISSING_DEDUCT,

        /**
         * 有这一号，数量与订单不同。
         */
        COUNT_MISMATCH,

        /**
         * 数量对，但账本没记。
         */
        NOT_LEDGERED,

        /**
         * 积分腿的单（{@code kind=POINT}），不走库存，不判。
         */
        NOT_STOCK_ORDER,

        /**
         * 加列之前的历史单（{@code kind=null}），从商品码反推不出腿，不判。
         */
        UNKNOWN_KIND
    }
}
