package com.spring.cloud.stock.service.dto;

import java.util.List;

/**
 * 批量查询扣减的结果。
 *
 * <p><b>查不到的号不返回</b>：调用方按「请求了但没有」判缺扣，比返回 {@code null} 干净——
 * 那样调用方还得区分「没扣」和「查不到」。</p>
 *
 * @param items 命中的扣减记录，顺序不保证
 */
public record StockDeductQueryResult(List<Item> items) {

    /**
     * 一条扣减记录。
     *
     * @param deductNo      幂等键
     * @param commodityCode 商品编码
     * @param count         扣减数量
     * @param ledgered      是否在账本里记了对应的 {@code OUT}（false 表示扣了没记账）
     */
    public record Item(String deductNo, String commodityCode, int count, boolean ledgered) {
    }
}
