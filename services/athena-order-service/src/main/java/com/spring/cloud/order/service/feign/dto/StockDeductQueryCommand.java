package com.spring.cloud.order.service.feign.dto;

import java.util.List;

/**
 * 批量查扣减结果的请求体。
 *
 * <p>与 stock-service 的 {@code StockDeductQueryRequest} 字段一一对应，不共享类——
 * 两个服务各自打包，共用 DTO 会把订单服务绑到库存服务的 jar 上。</p>
 *
 * @param deductNos 幂等键列表，最多 200 个
 */
public record StockDeductQueryCommand(List<String> deductNos) {
}
