package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 按操作人聚合的一行：这个人窗口内发了几次、红了几次、撤了几次、成功率多少。
 *
 * @param operator       名字；{@code null} 表示「这一组记录没记下人」（加列之前的老记录、
 *                       脚本解析不出名字时没传的），服务端不编造「未记录」这类字符串
 * @param releases       窗口内发布次数（kind=release）
 * @param failed         其中冒烟失败次数
 * @param rollbacks      窗口内回滚次数（kind=rollback）
 * @param successRate    (releases - failed) / releases，两位小数；没有发布时为 0
 * @param lastFinishedAt 这个人窗口内最后一条记录的时间（发布或回滚）
 */
public record ReleaseOperatorStatsItem(String operator, int releases, int failed, int rollbacks,
                                       double successRate, Instant lastFinishedAt) {
}
