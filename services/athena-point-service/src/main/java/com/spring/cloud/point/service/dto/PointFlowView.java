package com.spring.cloud.point.service.dto;

/**
 * 一条积分流水。时间在查询层就格式化成字符串，避免各客户端对 LocalDateTime 序列化格式理解不一致。
 *
 * @param messageId 来源消息标识，如 {@code order-created:42}
 * @param count     本次入账积分
 * @param orderId   来源订单，人工补发时可能为空
 * @param createdAt  入账时间，{@code yyyy-MM-dd HH:mm:ss.SSS}（Asia/Shanghai）
 */
public record PointFlowView(String messageId, int count, Integer orderId, String createdAt) {
}
