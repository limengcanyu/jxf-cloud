package com.spring.cloud.stock.service.controller;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.service.StockService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * <p>
 * 前端控制器
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Slf4j
@RestController
@RequestMapping("stock")
public class StockController {

    @Autowired
    private StockService stockService;

    /**
     * 减库存。
     *
     * <p>用 GET 是历史契约（order-service 的 Feign 客户端就是这么调的），它确实不是幂等操作，
     * 但改方法会同时改掉两个服务的接口，留作已知问题；参数校验与状态码在 service 层统一处理：
     * 400 参数非法、404 商品不存在、409 库存不足。</p>
     *
     * @param commodityCode 商品代码，必填
     * @param count         扣减数量，必须为正整数
     * @return {@code data=true} 表示扣减成功
     */
    @GetMapping(path = "/deduct")
    public Result deduct(String commodityCode, Integer count) {
        log.debug("StockController deduct ......");
        stockService.deduct(commodityCode, count);
        return Result.builder().code(Result.SUCCESS_CODE).message("ok").data(true).build();
    }

    /**
     * 减库存（幂等）。{@code deductNo} 由调用方生成，重复提交只扣一次。
     *
     * <p>返回体里带上扣减后的剩余库存；重复提交时 {@code applied=false}，库存不变。</p>
     *
     * @param request 请求体，声明为可选，缺体也走 service 校验，保证错误体始终是 {@code Result}
     */
    @PostMapping(path = "/deduct")
    public Result deduct(@RequestBody(required = false) StockDeductRequest request) {
        log.debug("StockController deduct ......");
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(stockService.deduct(request)).build();
    }

}
