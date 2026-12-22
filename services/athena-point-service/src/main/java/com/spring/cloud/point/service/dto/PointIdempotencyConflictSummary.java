package com.spring.cloud.point.service.dto;

import java.util.List;

/**
 * 幂等键冲突明细一页。
 *
 * @param kind      过滤的入口类型；不过滤时为 {@code null}
 * @param conflicts 本页明细，按 {@code id} 倒序
 * @param hasMore   是否还有下一页；用 {@code conflicts} 最后一条的 {@code id} 作为下一次的 {@code beforeId}
 */
public record PointIdempotencyConflictSummary(String kind, List<PointIdempotencyConflictView> conflicts,
                                              boolean hasMore) {
}
