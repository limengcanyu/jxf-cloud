package com.spring.cloud.order.service.feign;

import com.spring.cloud.common.circuitbreaker.support.ResultFallbackFactory;
import org.springframework.stereotype.Component;

/**
 * 库存服务降级：熔断打开或调用超时时返回 503/504，订单事务随异常回滚。
 */
@Component
public class StockFallbackFactory extends ResultFallbackFactory<StockFeignClient> {

    @Override
    protected StockFeignClient fallback(Throwable cause) {
        return (commodityCode, count) -> degrade(cause);
    }
}
