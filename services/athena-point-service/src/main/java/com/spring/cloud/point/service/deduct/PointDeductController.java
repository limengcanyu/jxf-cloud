package com.spring.cloud.point.service.deduct;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.point.service.dto.PointDeductRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 积分扣减接口。默认不装配：扣减直接减少用户资产，接入前必须先约定幂等键。
 */
@RestController
@RequestMapping("/point")
@ConditionalOnProperty(prefix = "athena.point.deduct", name = "enabled", havingValue = "true")
public class PointDeductController {

    private final PointDeductService pointDeductService;

    public PointDeductController(PointDeductService pointDeductService) {
        this.pointDeductService = pointDeductService;
    }

    /**
     * 扣减。请求体声明为可选，缺体也走 service 校验，保证错误体始终是 {@code Result}。
     */
    @PostMapping(path = "/deduct")
    public Result deduct(@RequestBody(required = false) PointDeductRequest request) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(pointDeductService.deduct(request)).build();
    }
}
