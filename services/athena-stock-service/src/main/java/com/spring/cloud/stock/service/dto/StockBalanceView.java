package com.spring.cloud.stock.service.dto;

import java.time.LocalDateTime;

/**
 * 单商品库存读数：现货与账本一起给，附两者是否一致。
 *
 * <p>{@code count} 是 {@code stock_tbl.count}；{@code ledgerBalance} 是该商品账本
 * <b>最新一笔</b>的 {@code balance_after}，不是 {@code SUM(delta)}——与对账第一条「账实不符」
 * 同一口径（见 {@code docs/design/stock-balance-query.md} 第 3 节）。</p>
 *
 * <p>没有账本记录（只有开账前的存量数据）时 {@code ledgerBalance}、{@code lastLedgerId}、
 * {@code lastChangedAt} 都是 {@code null}，{@code consistent} 为 {@code false}。</p>
 *
 * @author rock
 * @since 2026-12-24
 */
public record StockBalanceView(
        String commodityCode,
        int count,
        Integer ledgerBalance,
        boolean consistent,
        Long lastLedgerId,
        LocalDateTime lastChangedAt) {
}
