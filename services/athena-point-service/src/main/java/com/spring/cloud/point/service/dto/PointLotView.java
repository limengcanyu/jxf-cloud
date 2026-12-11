package com.spring.cloud.point.service.dto;

/**
 * 一条积分批次。
 *
 * @param messageId 建批时的幂等键（来源消息），如 {@code order-created:42} 或 {@code point-backfill:U1}
 * @param count     原始入账量
 * @param remaining 当前剩余量
 * @param expireAt  到期时间，{@code yyyy-MM-dd HH:mm:ss.SSS}（Asia/Shanghai）；永久批次为 null
 * @param createdAt 建批时间，格式同上
 * @param expired   是否已过期（按查询时刻判断，不改批次本身）
 */
public record PointLotView(String messageId, int count, int remaining, String expireAt, String createdAt,
                           boolean expired) {
}
