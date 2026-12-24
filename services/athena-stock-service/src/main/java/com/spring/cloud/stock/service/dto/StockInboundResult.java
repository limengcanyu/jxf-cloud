package com.spring.cloud.stock.service.dto;

/**
 * 补货入库的结果：这一次加了多少、加完之后是多少。
 *
 * <p>{@code applied=false} 表示这个 {@code inboundNo} 之前已经入过账，本次没有改动库存；
 * {@code balanceAfter} 仍然给当前余额，调用方不用再查一次。</p>
 *
 * <p>没有「账户」概念也没有拒绝原因：入库只可能成功、重放、冲突、参数错、商品不存在，
 * 前两种是 200，后三种是 4xx（见 {@code docs/design/stock-inbound.md} 第 3 节）。</p>
 *
 * @param inboundNo     请求带的补货单号（原样回，不带 {@code inbound-} 前缀）
 * @param commodityCode 商品编码
 * @param count         本次申请的入库数量
 * @param balanceAfter  返回时的库存；{@code applied=false} 时是当前值
 * @param applied       这次是否真的加了库存
 * @author rock
 * @since 2026-12-24
 */
public record StockInboundResult(String inboundNo, String commodityCode, int count,
                                 int balanceAfter, boolean applied) {
}
