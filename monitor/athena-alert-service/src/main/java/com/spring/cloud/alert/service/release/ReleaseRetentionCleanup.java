package com.spring.cloud.alert.service.release;

import java.time.Instant;
import java.util.List;

/**
 * 一次清理的结果：预演时 {@code dryRun=true}、{@code deleted=0}，只会告诉你「会删多少」。
 *
 * @param dryRun        是否只是预演
 * @param olderThanDays 判定用的天数
 * @param cutoff        截止时刻（闸门，不是删掉的边界）
 * @param wouldDelete   按清理前读数算出的应删行数
 * @param deleted       实际删除行数（JDBC 影响行数；预演恒为 0）
 * @param removed       会删/已删的那段范围；预演时是「将会删」，没有可删的行时两端为 null
 * @param applications  每个服务一行的读数
 */
public record ReleaseRetentionCleanup(boolean dryRun, int olderThanDays, Instant cutoff, int wouldDelete,
                                      int deleted, ReleaseRetentionRemoved removed,
                                      List<ReleaseRetentionItem> applications) {
}
