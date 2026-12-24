package com.spring.cloud.stock.service.dto;

/**
 * 一次库存调整的结果：调成多少、差了多少、调之前是多少。
 *
 * <p>{@code applied=false} 有两种情形，用 {@code delta} 区分：重放时 {@code delta} 是首次那一笔的差，
 * 而「盘出来与账面一样」（{@code NOOP}）时 {@code delta=0} 且一行都没写。
 * 这样调用方不用另加字段就能分清「重发」和「不用调」。</p>
 *
 * @param adjustNo      请求带的盘点单号（原样回）
 * @param commodityCode 商品编码
 * @param targetCount   请求的实际数
 * @param delta         本次变动，正为盘盈、负为盘亏；{@code NOOP} 时为 0
 * @param balanceBefore 调之前的库存
 * @param balanceAfter  调之后的库存
 * @param applied       这次是否真的改了库存
 * @author rock
 * @since 2026-12-24
 */
public record StockAdjustResult(String adjustNo, String commodityCode, int targetCount, int delta,
                                int balanceBefore, int balanceAfter, boolean applied) {
}
