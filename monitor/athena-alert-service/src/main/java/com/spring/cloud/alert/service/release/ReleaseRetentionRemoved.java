package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 一次清理要删/已删的那段记录的时间范围（按 {@code finished_at} 算）。
 * <p>
 * {@code cutoff} 是判定的闸门，不是删掉的边界：库里只到 11-20、闸门在 12-14 时，
 * 被删的几十行全落在 11-20 之前。只看 {@code cutoff} 会以为「清到了 12-14 为止」，
 * 复盘「为什么某天的记录没了」时就会找错方向。
 *
 * @param oldest 最早一条的结束时间；没有可删的行时为 null
 * @param newest 最晚一条的结束时间；没有可删的行时为 null
 */
public record ReleaseRetentionRemoved(Instant oldest, Instant newest) {

    /** 一条都不删：预演没有待删行、或真删时库里已经空了。 */
    public static ReleaseRetentionRemoved none() {
        return new ReleaseRetentionRemoved(null, null);
    }
}
