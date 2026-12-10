package com.spring.cloud.order.service.feign;

import com.spring.cloud.common.circuitbreaker.support.ResultFallbackFactory;
import org.springframework.stereotype.Component;

/**
 * 积分服务降级：熔断打开或调用超时时返回 503/504，订单事务随异常回滚。
 */
@Component
public class PointFallbackFactory extends ResultFallbackFactory<PointFeignClient> {

    @Override
    protected PointFeignClient fallback(Throwable cause) {
        return (pointCode, count) -> degrade(cause);
    }
}
