package com.spring.cloud.point.service.controller;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 幂等键冲突明细的只读查询。与 {@code GET /point/flow} 同级：只读、无开关。
 * 写入口（扣减/调账）本来默认不装配，明细表在有写入口时才会有内容。
 */
@RestController
@RequestMapping("/point")
public class PointIdempotencyConflictController {

    private final PointIdempotencyConflictService service;

    public PointIdempotencyConflictController(PointIdempotencyConflictService service) {
        this.service = service;
    }

    /**
     * 四个参数都声明成可选，缺参也走 service 校验，错误体始终是 {@code Result}。
     * {@code bizKey} 是精确匹配的那把幂等键，空白等于不传。
     */
    @GetMapping(path = "/idempotency-conflict")
    public Result conflicts(@RequestParam(value = "kind", required = false) String kind,
                            @RequestParam(value = "bizKey", required = false) String bizKey,
                            @RequestParam(value = "limit", required = false) Integer limit,
                            @RequestParam(value = "beforeId", required = false) Long beforeId) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(service.conflicts(kind, bizKey, limit, beforeId)).build();
    }
}
