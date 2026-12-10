package com.spring.cloud.order.service.feign;

import com.spring.cloud.common.dto.Result;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(name = "spring-cloud-point-service", url = "${point.service.url:}",
        fallbackFactory = PointFallbackFactory.class)
public interface PointFeignClient {

    @GetMapping("point/increase")
    Result increase(@RequestParam("pointCode") String pointCode, @RequestParam("count") Integer count);

}
