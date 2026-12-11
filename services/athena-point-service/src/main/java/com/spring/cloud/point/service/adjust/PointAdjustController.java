package com.spring.cloud.point.service.adjust;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.point.service.dto.PointAdjustRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 人工调账接口。默认不装配：高危写接口「默认不存在」比「存在但靠 if 挡着」更难被误开，
 * 关闭时路径直接 404。
 */
@RestController
@RequestMapping("/point")
@ConditionalOnProperty(prefix = "athena.point.adjust", name = "enabled", havingValue = "true")
public class PointAdjustController {

    private final PointAdjustService pointAdjustService;

    public PointAdjustController(PointAdjustService pointAdjustService) {
        this.pointAdjustService = pointAdjustService;
    }

    /**
     * 查某账户的调账记录。三个参数都声明成可选，缺参也走 service 校验，
     * 错误体始终是 {@code Result}。
     */
    @GetMapping(path = "/adjust")
    public Result adjusts(@RequestParam(value = "pointCode", required = false) String pointCode,
                          @RequestParam(value = "limit", required = false) Integer limit,
                          @RequestParam(value = "beforeId", required = false) Long beforeId) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(pointAdjustService.adjusts(pointCode, limit, beforeId)).build();
    }

    /**
     * 调账。请求体声明为可选，缺体也走 service 校验，保证错误体始终是 {@code Result}。
     */
    @PostMapping(path = "/adjust")
    public Result adjust(@RequestBody(required = false) PointAdjustRequest request) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(pointAdjustService.adjust(request)).build();
    }
}
