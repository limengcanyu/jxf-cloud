package com.spring.cloud.point.service.reconcile;

/**
 * 余额与批次合计不一致的账户。
 *
 * @param pointCode 积分账户
 * @param balance   {@code point_tbl} 里的余额
 * @param lotTotal  {@code point_lot.remaining} 合计
 */
public record LotMismatch(String pointCode, int balance, int lotTotal) {

    /**
     * @return 余额 - 批次合计；正数表示有余额没有批次支撑（过期时找不到该扣哪批）
     */
    public int diff() {
        return balance - lotTotal;
    }
}
