package com.spring.cloud.stock.service.dto;

/**
 * 库存扣减请求（POST）。
 *
 * @param deductNo      幂等键，调用方生成（订单号 / 出库单号），全局唯一，最长 64
 * @param commodityCode 商品编码，必填
 * @param count         扣减数量，正整数
 */
public record StockDeductRequest(String deductNo, String commodityCode, Integer count) {
}
