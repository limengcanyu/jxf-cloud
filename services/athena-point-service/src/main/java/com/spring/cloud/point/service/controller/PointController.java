package com.spring.cloud.point.service.controller;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.point.service.service.PointService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>
 *  前端控制器
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Slf4j
@RestController
@RequestMapping("/point")
public class PointController {

    @Autowired
    private PointService pointService;

    /**
     * 增积分
     *
     * @param pointCode     积分代码
     * @param count         数量
     * @return
     */
    @GetMapping(path = "/increase")
    public Result increase(String pointCode, Integer count) {
        log.debug("PointController deduct pointCode: {} count: {} ......", pointCode, count);
        pointService.increase(pointCode, count);
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(true).build();
    }

    /**
     * 查一个账户的余额与最近流水。
     *
     * <p>两个参数都声明成可选：缺参也走 service 校验，返回结构与业务码统一的 {@code Result}，
     * 而不是 Spring 默认的 ProblemDetail——调用方不应该为同一个接口准备两套错误解析。
     *
     * @param pointCode 积分账户，必填
     * @param limit     返回条数，默认 20，范围 1~100
     */
    @GetMapping(path = "/flow")
    public Result flow(@RequestParam(value = "pointCode", required = false) String pointCode,
                       @RequestParam(value = "limit", required = false) Integer limit) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(pointService.flows(pointCode, limit)).build();
    }

    /**
     * 查一个账户的积分批次：剩余明细与余额、批次合计、过期剩余汇总。
     *
     * <p>只读接口，不改余额也不触发过期清理。明细排序与扣减顺序一致，
     * 返回的第一条就是下一笔扣减会先消耗的批次。</p>
     *
     * @param pointCode      积分账户，必填
     * @param limit          明细条数，默认 50，范围 1~200
     * @param includeExpired 是否带上「已过期但仍有剩余」的批次，默认 false
     */
    @GetMapping(path = "/lot")
    public Result lot(@RequestParam(value = "pointCode", required = false) String pointCode,
                      @RequestParam(value = "limit", required = false) Integer limit,
                      @RequestParam(value = "includeExpired", required = false) Boolean includeExpired) {
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(pointService.lots(pointCode, limit, includeExpired)).build();
    }
}
