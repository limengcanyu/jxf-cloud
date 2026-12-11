package com.spring.cloud.point.service.dto;

import java.util.List;

/**
 * 单账户的积分批次视图：明细与汇总放在一次响应里。
 *
 * <p>{@code balance} 与 {@code lotTotal} 一起返回，等于把对账的第三条检查搬到接口上：
 * 正常两者相等，不相等说明账已经不平，不需要等对账任务跑。</p>
 *
 * @param pointCode        积分账户
 * @param balance          当前余额，读 {@code point_tbl}
 * @param lotTotal         所有批次剩余合计（含已过期未清的）
 * @param availableTotal   未过期批次的剩余合计，即当前真正能用的积分
 * @param availableLots    未过期且有剩余的批次数，不受 limit 影响
 * @param expiredRemaining 已过期但仍有剩余的合计；大于 0 说明过期清理没跑
 * @param nextExpireAt     最近一次到期时间，无则 null
 * @param lots             批次明细，按扣减顺序排列
 */
public record PointLotSummary(String pointCode, int balance, int lotTotal, int availableTotal, int availableLots,
                              int expiredRemaining, String nextExpireAt, List<PointLotView> lots) {
}
