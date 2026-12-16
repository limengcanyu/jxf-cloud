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
 * @param successRate    成功率 = (releases - failed) / releases，保留两位小数；没有发布时为 0
 * @param lastFinishedAt 窗口内最后一条记录的时间（发布或回滚）
 * @param lastOk         窗口内最后一条是否为「好」：发布看冒烟结论，回滚恒为 true
 * @param lastKind       窗口内最后一条的类型（release / rollback）
 */
public record ReleaseStatsItem(String application, int releases, int failed, int rollbacks, int reboots,
                               double successRate,
                               Instant lastFinishedAt, boolean lastOk, String lastKind) {
}
