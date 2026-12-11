package com.spring.cloud.point.service.dto;

/**
 * 人工调账请求。
 *
 * @param adjustNo  幂等键，调用方生成（单据号 / UUID），全局唯一
 * @param pointCode 积分账户
 * @param count     变动值，正数加、负数减，不能为 0；{@code REPAIR} 模式下不使用
 * @param mode      {@code COMPENSATE}（默认，业务补偿）或 {@code REPAIR}（以流水为准修余额）
 * @param reason    调账原因，必须写清是哪笔差异
 * @param operator  操作人
 */
public record PointAdjustRequest(String adjustNo, String pointCode, Integer count, String mode, String reason,
                                 String operator) {
}
