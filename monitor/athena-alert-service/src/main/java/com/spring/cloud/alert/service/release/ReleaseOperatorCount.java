package com.spring.cloud.alert.service.release;

import java.time.Instant;

/**
 * 按操作人分组后的原始计数：成功率这类派生值不在 SQL 里算，留给服务层（除零与保留位数都在 Java 里更清楚）。
 *
 * @param operator       名字，可空（这一组是「没记下人」）
 * @param releases       窗口内发布次数
 * @param failed         其中冒烟失败次数
 * @param rollbacks      窗口内回滚次数
 * @param lastFinishedAt 这一组最后一条记录的时间
 */
public record ReleaseOperatorCount(String operator, int releases, int failed, int rollbacks,
                                   Instant lastFinishedAt) {
}
