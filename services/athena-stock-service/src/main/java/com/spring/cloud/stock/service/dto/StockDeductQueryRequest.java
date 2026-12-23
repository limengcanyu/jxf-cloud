package com.spring.cloud.stock.service.dto;

import java.util.List;

/**
 * 批量按幂等键查扣减结果（订单侧履约对账用）。
 *
 * @param deductNos 幂等键列表，不能为空、最多 200 个；重复的会被去重
 */
public record StockDeductQueryRequest(List<String> deductNos) {
}
