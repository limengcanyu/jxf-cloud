package com.spring.cloud.point.service.dto;

/**
 * 一条幂等键冲突明细。
 *
 * @param id           自增主键，同时是下一页的 {@code beforeId} 游标
 * @param kind         入口：{@code DEDUCT}/{@code ADJUST}/{@code CREDIT}
 * @param bizKey       被复用的幂等键
 * @param expectedCode 库里那一笔的账户（先入账的）
 * @param expectedCount 库里那一笔的数量
 * @param actualCode   本次请求的账户（被拒的）
 * @param actualCount  本次请求的数量
 * @param createdAt    冲突发生时间
 */
public record PointIdempotencyConflictView(long id, String kind, String bizKey, String expectedCode,
                                           int expectedCount, String actualCode, int actualCount,
                                           String createdAt) {
}
