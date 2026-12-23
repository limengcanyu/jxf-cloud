package com.spring.cloud.order.service.feign.dto;

import java.util.List;

/**
 * 批量查扣减结果的响应。
 *
 * <p>查不到的号不在 {@code items} 里——订单对账按「请求了但没有」判缺扣。</p>
 *
 * @param items 命中的扣减记录
 */
public record StockDeductQueryView(List<Item> items) {

    /**
     * 一条扣减记录。
     *
     * @param deductNo      幂等键
     * @param commodityCode 商品编码
     * @param count         扣减数量
     * @param ledgered      库存侧是否记了对应的账本行
     */
    public record Item(String deductNo, String commodityCode, Integer count, boolean ledgered) {
    }
}
