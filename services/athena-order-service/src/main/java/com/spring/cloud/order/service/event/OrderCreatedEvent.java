package com.spring.cloud.order.service.event;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 下单成功事件。只放消费方真正需要的字段，不放整单结算细节。
 */
public record OrderCreatedEvent(
        Integer orderId,
        String userId,
        String commodityCode,
        Integer count,
        BigDecimal money,
        Instant createdAt) {
}
