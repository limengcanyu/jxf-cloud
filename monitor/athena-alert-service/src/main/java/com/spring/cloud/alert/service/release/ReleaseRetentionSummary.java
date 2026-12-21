package com.spring.cloud.alert.service.release;

import java.time.Instant;
import java.util.List;

/**
 * 发布记录容量视图：整体读数 + 每个服务一行，供「要不要清、清哪天以前的」拍板。
 *
 * @param olderThanDays    本次判定用的天数（已按 30..3650 校验/夹断）
 * @param cutoff           换算出来的截止时刻：早于它的记录算「超期」
 * @param total            全部行数（按 application 过滤后）
 * @param older            超期行数
 * @param wouldDelete      真删会消失的行数（扣掉每个服务被钉住的最新一条）
 * @param pinned           最新一条也超期的服务数
 * @param tiers            按窗口分档的参考表（固定 30/90/180/365 天），与本次的 olderThanDays 无关
 * @param oldestFinishedAt 最老一条的结束时间，没有记录时为 null
 * @param newestFinishedAt 最新一条的结束时间，没有记录时为 null
 */
public record ReleaseRetentionSummary(int olderThanDays, Instant cutoff, int total, int older, int wouldDelete,
                                      int pinned, List<ReleaseRetentionTier> tiers,
                                      Instant oldestFinishedAt, Instant newestFinishedAt,
                                      List<ReleaseRetentionItem> applications) {
}
