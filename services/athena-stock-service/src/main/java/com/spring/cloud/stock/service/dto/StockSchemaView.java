package com.spring.cloud.stock.service.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 库存结构的体检结论：三条 {@code CHECK} 与三条 {@code idx_created_at} 逐条报在不在。
 *
 * <p>{@code checked} 固定按 {@code chk_stock_count}、{@code chk_ledger_kind}、{@code chk_ledger_delta}、
 * {@code stock_ledger.idx_created_at}、{@code stock_deduct.idx_created_at}、
 * {@code stock_adjust.idx_created_at} 的顺序给六条，缺的和在的都列出来（值班一眼看全，不用对照文档）。</p>
 *
 * <p>{@code alter} 只在缺失时有值，在位时是 {@code null}——在位还给一句可粘贴的 DDL，
 * 会让人以为还得再跑一次。</p>
 *
 * <p>{@code checkedAt} 说明这是哪一刻看的；端点不缓存，每次调用都是现查。</p>
 *
 * @author rock
 * @since 2026-12-24
 */
public record StockSchemaView(boolean allPresent, List<Checked> checked, LocalDateTime checkedAt) {

    /**
     * 一条约束或索引的现状。
     *
     * @param table   所属表
     * @param name    约束名或索引名（按名字认，不解析 CHECK 表达式与索引列）
     * @param present 在不在
     * @param alter   缺失时可直接粘贴的补丁；在位时 {@code null}
     */
    public record Checked(String table, String name, boolean present, String alter) {
    }
}
