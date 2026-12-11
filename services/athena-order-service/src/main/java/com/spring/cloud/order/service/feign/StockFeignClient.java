package com.spring.cloud.order.service.feign;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.order.service.feign.dto.StockDeductCommand;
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

}
