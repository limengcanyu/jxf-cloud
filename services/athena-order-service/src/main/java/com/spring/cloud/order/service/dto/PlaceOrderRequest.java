package com.spring.cloud.order.service.dto;

/**
 * 下单请求。
 *
 * @param requestNo     幂等键，调用方生成（前端 uuid / 网关 request id），必填、最长 64
 * @param userId        下单用户，必填
 * @param commodityCode 商品编码，必填
 * @param count         数量，正整数
 */
public record PlaceOrderRequest(String requestNo, String userId, String commodityCode, Integer count) {
}
