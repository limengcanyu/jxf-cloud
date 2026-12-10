package com.spring.cloud.point.service.reconcile;

/**
 * 一条对账差异。
 *
 * @param pointCode 积分账户
 * @param balance   {@code point_tbl} 里的余额
 * @param flowTotal {@code point_flow} 的流水合计
 */
public record BalanceMismatch(String pointCode, int balance, int flowTotal) {

    /**
     * @return 余额 - 流水合计；正数表示余额多了，负数表示余额少了或账户行整个丢了
     */
    public int diff() {
        return balance - flowTotal;
    }
}
