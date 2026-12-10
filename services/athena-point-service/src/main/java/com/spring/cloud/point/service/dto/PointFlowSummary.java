package com.spring.cloud.point.service.dto;

import java.util.List;

/**
 * 单账户的积分视图：余额与最近流水放在一次响应里。
 *
 * <p>拆成两个接口的话，调用方拼出来的「余额 + 明细」可能对不上（中间正好入账一笔），
 * 对账时最难解释的就是这种不一致。
 *
 * @param pointCode 积分账户
 * @param balance   当前余额，读 {@code point_tbl}，不用流水求和
 * @param flows     最近流水，按时间倒序
 */
public record PointFlowSummary(String pointCode, int balance, List<PointFlowView> flows) {
}
