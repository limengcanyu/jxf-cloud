package com.spring.cloud.order.service.feign;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.order.service.feign.dto.StockDeductCommand;
import com.spring.cloud.order.service.feign.dto.StockDeductQueryCommand;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/**
 * 库存服务客户端。
 *
 * <p>走 {@code POST /stock/deduct} 并带幂等键：Seata 分支重试、Feign 超时重发都可能把同一个扣减
 * 发两次，带 {@code deductNo} 才能保证只扣一次。老接口 {@code GET /stock/deduct} 没有幂等键，不再使用。</p>
 */
@FeignClient(name = "spring-cloud-stock-service", url = "${stock.service.url:}",
        fallbackFactory = StockFallbackFactory.class)
public interface StockFeignClient {

    @PostMapping("stock/deduct")
    Result deduct(@RequestBody StockDeductCommand command);

    /**
     * 批量查「这些号到底扣了没有、扣了多少、记账了没有」（只读，履约对账用）。
     *
     * <p>降级时返回 503/504，对账侧据此判「这一轮没结论」——绝不能当成「都没有扣」。</p>
     */
    @PostMapping("stock/deduct/query")
    Result queryDeducts(@RequestBody StockDeductQueryCommand command);

}
