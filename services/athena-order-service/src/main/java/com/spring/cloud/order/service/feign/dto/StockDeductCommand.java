package com.spring.cloud.order.service.feign.dto;

/**
 * 调用库存服务扣减的请求体。
 *
 * <p>与 stock-service 的 {@code StockDeductRequest} 字段一一对应，但不共享类——两个服务各自打包，
 * 共用 DTO 会把订单服务绑到库存服务的 jar 上。</p>
 *
 * @param deductNo      幂等键，用订单主键生成（{@code order-<id>}）
 * @param commodityCode 商品编码
 * @param count         扣减数量
 */
public record StockDeductCommand(String deductNo, String commodityCode, Integer count) {
}
