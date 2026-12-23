package com.spring.cloud.stock.service.controller;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.stock.service.dto.StockDeductQueryRequest;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.service.DeductQueryService;
import com.spring.cloud.stock.service.service.StockService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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

    @Autowired
    private DeductQueryService deductQueryService;

    /**
     * 减库存（幂等）。{@code deductNo} 由调用方生成，重复提交只扣一次。
     *
     * <p>只有 POST：老接口 {@code GET /stock/deduct} 没有幂等键、重发就重复扣，已删除
     * （见 {@code docs/design/stock-deduct.md} 第 8 节）。</p>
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

    /**
     * 批量按幂等键查扣减结果（只读，订单侧履约对账用）。
     *
     * <p>用 POST 是因为一次要带最多 200 个号，塞进 URL 不现实。查不到的号不出现在结果里，
     * 调用方按「请求了但没有」判缺扣；{@code ledgered} 顺手带出，省一次账本查询。</p>
     *
     * @param request 请求体，声明为可选，缺体走 service 校验，保证错误体始终是 {@code Result}
     */
    @PostMapping(path = "/deduct/query")
    public Result queryDeducts(@RequestBody(required = false) StockDeductQueryRequest request) {
        log.debug("StockController queryDeducts ......");
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(deductQueryService.query(request)).build();
    }
}
