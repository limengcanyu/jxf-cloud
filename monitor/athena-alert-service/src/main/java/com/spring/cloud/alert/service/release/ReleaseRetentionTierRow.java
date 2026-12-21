package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 仓储层的分档读数：一个服务一行，{@code older[i]} 对应传入的第 i 个 cutoff。
 * <p>
 * 只装 SQL 能算出来的东西（各组行数、最老/最新时间）；{@code pinned} 与 {@code wouldDelete}
 * 是「每个服务留最新一条」这条规则算出来的，留在服务层。
 *
 * @param application      服务名
 * @param total            该服务总行数
 * @param older            各档 cutoff 之前的行数，顺序与传入的 cutoffs 一致
 * @param newestFinishedAt 该服务最新一条的结束时间
 */
public record ReleaseRetentionTierRow(String application, int total, int[] older, Instant newestFinishedAt) {

    /**
     * 取第 index 档的超期行数。
     *
     * @param index 档位下标
     * @return 该档 cutoff 之前的行数
     */
    public int olderAt(int index) {
        return older[index];
    }
}
