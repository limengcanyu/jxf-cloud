package com.spring.cloud.point.service.dto;

/**
 * 一条调账记录。
 *
 * @param id            自增主键，同时是下一页的 {@code beforeId} 游标
 * @param adjustNo      幂等键
 * @param count         实际生效差额
 * @param balanceBefore 调账前余额
 * @param balanceAfter  调账后余额
 * @param reason        调账原因
 * @param operator      操作人
 * @param createdAt     调账时间
 */
public record PointAdjustView(long id, String adjustNo, int count, int balanceBefore, int balanceAfter,
                              String reason, String operator, String createdAt) {
}
