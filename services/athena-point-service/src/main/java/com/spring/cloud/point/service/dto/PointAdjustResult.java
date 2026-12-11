package com.spring.cloud.point.service.dto;

/**
 * 调账结果。
 *
 * <p>重复 {@code adjustNo} 也返回 200，此时 {@code applied=false} 且余额字段是首次调账的结果——
 * 调用方重试时最需要知道的是「到底成没成、现在余额多少」。
 *
 * @param adjustNo      幂等键
 * @param pointCode     积分账户
 * @param count         实际生效的差额（{@code balanceAfter - balanceBefore}），REPAIR 模式下即当轮差额
 * @param balanceBefore 调账前余额
 * @param balanceAfter  调账后余额
 * @param applied       本次是否真正改动余额；false 表示幂等命中或账已平
 */
public record PointAdjustResult(String adjustNo, String pointCode, int count, int balanceBefore,
                                int balanceAfter, boolean applied) {
}
