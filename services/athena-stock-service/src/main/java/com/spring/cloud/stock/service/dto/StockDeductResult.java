package com.spring.cloud.stock.service.dto;

/**
 * 库存扣减结果。
 *
 * @param deductNo      幂等键；GET 这条老路径没有幂等键，为 null
 * @param commodityCode 商品编码
 * @param count         本次扣减数量
 * @param remaining     扣减后的剩余库存
 * @param applied       true 表示这次真的扣了；false 表示同一 deductNo 之前已经扣过，本次没有改动
 */
public record StockDeductResult(String deductNo, String commodityCode, int count, int remaining, boolean applied) {
}
