package com.spring.cloud.point.service.dto;

import java.util.List;

/**
 * 某账户的调账记录一页。
 *
 * @param pointCode 积分账户
 * @param adjusts   本页记录，按 {@code id} 倒序
 * @param hasMore   是否还有下一页；用 {@code adjusts} 最后一条的 {@code id} 作为下一次的 {@code beforeId}
 */
public record PointAdjustSummary(String pointCode, List<PointAdjustView> adjusts, boolean hasMore) {
}
