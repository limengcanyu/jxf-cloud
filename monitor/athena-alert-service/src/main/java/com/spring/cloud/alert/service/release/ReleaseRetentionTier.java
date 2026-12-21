package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 留存视图里的一档：某个窗口下有多少行超期、真按这个窗口清会少多少行。
 * <p>
 * 四档固定 {@code 30 / 90 / 180 / 365} 天，与请求里的 {@code olderThanDays} 无关——它们回答的是
 * 「窗口开多大能一次处理掉多少」，是调参参考表，不是这次判定的结果。
 *
 * @param days        窗口天数
 * @param cutoff      该档算出来的截止时刻（同一时刻减出来的，四档之间严格可比）
 * @param older       {@code finished_at} 早于 cutoff 的行数
 * @param wouldDelete 扣掉被钉住的最新一条后，真删会消失的行数
 * @param pinned      该窗口下「最新一条也超期」的服务数
 */
public record ReleaseRetentionTier(int days, Instant cutoff, int older, int wouldDelete, int pinned) {
}
