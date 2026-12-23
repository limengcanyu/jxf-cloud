package com.spring.cloud.order.service.feign;

import com.spring.cloud.common.circuitbreaker.support.ResultFallbackFactory;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.order.service.feign.dto.StockDeductCommand;
import com.spring.cloud.order.service.feign.dto.StockDeductQueryCommand;
import org.springframework.stereotype.Component;

/**
 * 库存服务降级：熔断打开或调用超时时返回 503/504，订单事务随异常回滚。
 */
@Component
public class StockFallbackFactory extends ResultFallbackFactory<StockFeignClient> {

    /**
     * 两个方法都降级成同一个 503/504 响应。用匿名实现而不是 lambda：接口已经不止一个方法，
     * 加查询方法时必须显式实现，编译器会替我们记住。
     */
    @Override
    protected StockFeignClient fallback(Throwable cause) {
        return new StockFeignClient() {

            @Override
            public Result deduct(StockDeductCommand command) {
                return degrade(cause);
            }

            @Override
            public Result queryDeducts(StockDeductQueryCommand command) {
                return degrade(cause);
            }
        };
    }
}
