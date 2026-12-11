package com.spring.cloud.point.service.dto;

/**
 * 扣减结果。
 *
 * @param deductNo     幂等键
 * @param pointCode    积分账户
 * @param count        本次扣减数量，正数
 * @param balanceAfter 本次调用结束后的余额：首次是扣完的余额，重复请求是当前余额
 * @param applied      本次是否真正扣减；false 表示幂等命中
 */
public record PointDeductResult(String deductNo, String pointCode, int count, int balanceAfter, boolean applied) {
}
