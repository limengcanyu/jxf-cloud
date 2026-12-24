package com.spring.cloud.stock.service.controller;

import com.spring.cloud.common.dto.Result;
import com.spring.cloud.stock.service.dto.StockAdjustRequest;
import com.spring.cloud.stock.service.dto.StockDeductQueryRequest;
import com.spring.cloud.stock.service.dto.StockInboundRequest;
import com.spring.cloud.stock.service.dto.StockDeductRequest;
import com.spring.cloud.stock.service.service.DeductQueryService;
import com.spring.cloud.stock.service.service.StockService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
     * 人工调整（幂等）：按盘点出来的实际数把库存置过去，差额记一笔 {@code ADJUST} 账。
     *
     * <p>为什么按「数出来多少」而不是「差多少」：盘点现场数的是 93，不是 {@code -2}；
     * 让调用方先查库存再算差，那一刻的数已经不是调整时的数了。</p>
     *
     * <p>盘点数与账面一样时一行都不写（{@code applied=false}、{@code delta=0}），
     * 所以「重发」与「不用调」能靠 {@code delta} 分开。见 {@code docs/design/stock-adjust.md}。</p>
     *
     * @param request 请求体，声明为可选，缺体也走 service 校验，保证错误体始终是 {@code Result}
     */
    @PostMapping(path = "/adjust")
    public Result adjust(@RequestBody(required = false) StockAdjustRequest request) {
        log.debug("StockController adjust ......");
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(stockService.adjust(request)).build();
    }

    /**
     * 补货入库（幂等）。{@code inboundNo} 是补货单号，重发只加一次。
     *
     * <p>与扣减写在同一个账本上（{@code kind=IN}、{@code delta} 为正），<b>不经过</b>扣减那张幂等表：
     * 入库本身就是一笔账，{@code stock_ledger.uk_kind_ref} 就是幂等键
     * （见 {@code docs/design/stock-inbound.md} 第 2 节）。</p>
     *
     * <p>返回体里带加完之后的库存；重发时 {@code applied=false}，库存不变。</p>
     *
     * @param request 请求体，声明为可选，缺体也走 service 校验，保证错误体始终是 {@code Result}
     */
    @PostMapping(path = "/inbound")
    public Result inbound(@RequestBody(required = false) StockInboundRequest request) {
        log.debug("StockController inbound ......");
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(stockService.inbound(request)).build();
    }

    /**
     * 单商品还有多少：现货数与账本最新余额一起给，附 {@code consistent}（只读）。
     *
     * <p>没有账本记录时 {@code ledgerBalance=null}、{@code consistent=false}，仍是 200；
     * 商品不存在是 404，不拿 {@code count=0} 冒充。见 {@code docs/design/stock-balance-query.md}。</p>
     *
     * @param commodityCode 商品编码，缺省交给 service 校验，保证错误体始终是 {@code Result}
     */
    @GetMapping(path = "/balance")
    public Result balance(@RequestParam(name = "commodityCode", required = false) String commodityCode) {
        log.debug("StockController balance ......");
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(stockService.balance(commodityCode)).build();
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
