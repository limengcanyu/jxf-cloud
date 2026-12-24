package com.spring.cloud.order.service.dto;

import java.time.ZonedDateTime;
import java.util.List;

/**
 * 订单「腿」体检：整张表里有多少行的 {@code kind} 判不了。
 *
 * <p>{@code dirty} 只装**非法**值（非空、又不是 {@code STOCK}/{@code POINT}），按行数倒序；
 * {@code nullRows} 单独给、不算脏——{@code NULL} 是历史单的合法状态，但对账与单笔体检都判不了它，
 * 值班需要知道「有多少单天生判不了」（见 {@code docs/design/order-kind-audit.md} 第 3 节）。</p>
 *
 * @param clean      没有非法值时为 {@code true}
 * @param dirty      非法值分组，按行数倒序；干净时为空数组而不是 {@code null}
 * @param nullRows   {@code kind IS NULL} 的行数
 * @param checkedAt  这次查询的时刻，不缓存
 * @author rock
 * @since 2026-12-24
 */
public record OrderKindAuditView(
        boolean clean,
        List<Dirty> dirty,
        long nullRows,
        ZonedDateTime checkedAt) {

    /**
     * 一类非法值有多少行。
     *
     * @param kind 表里实际存的值（原样返回，方便直接拿去改数据）
     * @param rows 行数
     */
    public record Dirty(String kind, long rows) {
    }
}
