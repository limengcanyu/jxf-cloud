package com.spring.cloud.stock.service.dto;

/**
 * 补货入库请求：带单号，重发只加一次。
 *
 * <p>与扣减对称但不共用类型：扣减的 {@code deductNo} 由调用方按业务推导（{@code order-<id>}），
 * 入库的 {@code inboundNo} 是采购/补货自己的单号，两者长度与语义都不同
 * （见 {@code docs/design/stock-inbound.md}）。</p>
 *
 * @param inboundNo     补货单号，必填，最长 64 个字符；不得以 {@code opening-} 开头
 * @param commodityCode 商品编码，必填，最长 64 个字符；商品必须已存在
 * @param count         本次入库数量，1..1 000 000
 * @author rock
 * @since 2026-12-24
 */
public record StockInboundRequest(String inboundNo, String commodityCode, Integer count) {
}
