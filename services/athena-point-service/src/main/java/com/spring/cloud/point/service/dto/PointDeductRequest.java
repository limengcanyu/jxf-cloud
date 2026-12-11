package com.spring.cloud.point.service.dto;

/**
 * 积分扣减请求。
 *
 * @param deductNo  幂等键，调用方生成（订单号 / 兑换单号），全局唯一
 * @param pointCode 积分账户
 * @param count     扣减数量，正数；方向由接口决定，不收负数
 * @param orderId   来源订单，可为空
 */
public record PointDeductRequest(String deductNo, String pointCode, Integer count, Integer orderId) {
}
