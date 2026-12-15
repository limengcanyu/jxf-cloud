package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 某个服务的留存读数：一共多少行、其中超过 cutoff 的多少、真删会少多少。
 * <p>
 * 仓储只填 total / older / oldest / newest；{@code pinned} 与 {@code wouldDelete} 是「每个服务留最新一条」
 * 这条规则算出来的，放在服务层，别让 SQL 既负责统计又负责策略。
 *
 * @param total            该服务总行数
 * @param older            其中 finished_at 早于 cutoff 的行数
 * @param wouldDelete      真删时会消失的行数（已扣掉被钉住的最新一条）
 * @param oldestFinishedAt 该服务最老一条的结束时间
 * @param newestFinishedAt 该服务最新一条的结束时间
 * @param pinned           最新一条也早于 cutoff：清理时它会被留下来
 */
public record ReleaseRetentionItem(String application, int total, int older, int wouldDelete,
                                   Instant oldestFinishedAt, Instant newestFinishedAt, boolean pinned) {
}
