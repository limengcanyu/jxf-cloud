package com.spring.cloud.order.service.dto;

import java.math.BigDecimal;

/**
 * 下单结果视图。不再透传库存服务的原始返回值——下单方看到的是订单。
 *
 * @param orderId       订单号；重发时是**第一次**那笔订单的号
 * @param userId        下单用户
 * @param commodityCode 商品编码
 * @param count         数量
 * @param money         金额（单价 5 元 × 数量）
 * @param duplicated    true 表示同一个 requestNo 之前已经下过单，本次没有新动作
 */
public record PlaceOrderView(Integer orderId, String userId, String commodityCode, Integer count,
                             BigDecimal money, boolean duplicated) {

    /**
     * 由订单实体构造。
     */
    public static PlaceOrderView of(com.spring.cloud.order.service.entity.Order order, boolean duplicated) {
        return new PlaceOrderView(order.getId(), order.getUserId(), order.getCommodityCode(), order.getCount(),
                order.getMoney(), duplicated);
    }
}
