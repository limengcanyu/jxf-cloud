package com.spring.cloud.order.service.feign;

import com.spring.cloud.common.dto.Result;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = "spring-cloud-stock-service", url = "${stock.service.url:}",
        fallbackFactory = StockFallbackFactory.class)
public interface StockFeignClient {

    @GetMapping("stock/deduct")
    Result deduct(@RequestParam("commodityCode") String commodityCode, @RequestParam("count") Integer count);

}
