package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 发布统计里的一行：某服务在时间窗内的发布/失败/回滚次数，以及窗口内最后一次的性质。
 * <p>
 * 次数与「最后一次」分开取，因为一个是聚合、一个是明细；合在一条 SQL 里要么靠窗口函数，
 * 要么靠相关子查询，都比多一条语句难读。
 *
 * @param releases       窗口内发布次数（kind=release）
 * @param failed         窗口内冒烟失败次数（kind=release 且 smoke_ok=0）
 * @param rollbacks      窗口内回滚次数（kind=rollback）
 * @param reboots        窗口内「相邻两次发布用的是同一个镜像」的次数：发版很勤但版本没动
 * @param rollbackSamples 参与「活了多久」计算的回滚次数：窗口内、且能找到它撤的那一版
 * @param avgRollbackAfterMinutes 被撤那版平均活了多少分钟（一位小数）；没有样本时为 null，
 *                        0 会被读成「一发布就被撤」，那是相反的意思
 * @param maxRollbackAfterMinutes 同上，最久的一次
 * @param successRate    成功率 = (releases - failed) / releases，保留两位小数；没有发布时为 0
 * @param lastFinishedAt 窗口内最后一条记录的时间（发布或回滚）
 * @param lastOk         窗口内最后一条是否为「好」：发布看冒烟结论，回滚恒为 true
 * @param lastKind       窗口内最后一条的类型（release / rollback）
 */
public record ReleaseStatsItem(String application, int releases, int failed, int rollbacks, int reboots,
                               int rollbackSamples, Double avgRollbackAfterMinutes,
                               Double maxRollbackAfterMinutes, double successRate,
                               Instant lastFinishedAt, boolean lastOk, String lastKind) {
}
