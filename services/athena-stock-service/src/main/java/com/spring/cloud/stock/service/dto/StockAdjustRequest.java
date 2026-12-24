package com.spring.cloud.stock.service.dto;

/**
 * 人工调整库存（盘点）：按「数出来的实际数」调，不按差额。
 *
 * <p>盘点现场数的是 93，不是 {@code -2}。差额由服务算——让调用方先查当前库存再算差，
 * 在并发下那一刻的数已经不是调整时的数了（见 {@code docs/design/stock-adjust.md} 第 3 节）。</p>
 *
 * @param adjustNo     盘点单号，必填，最长 64；重发只调一次
 * @param commodityCode 商品编码，必填，最长 64；商品必须已存在
 * @param targetCount  实际数出来的数量，0..1 000 000（盘成 0 是正常动作）
 * @param reason       为什么调，必填，最长 200
 * @param operator     谁调的，必填，最长 64
 * @author rock
 * @since 2026-12-24
 */
public record StockAdjustRequest(String adjustNo, String commodityCode, Integer targetCount,
                                 String reason, String operator) {
}
