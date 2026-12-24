package com.spring.cloud.order.service.reconcile;

import com.spring.cloud.common.dto.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 单张单的扣减体检端点：只读、幂等、随时可跑，不依赖 {@code athena.order.reconcile.enabled}。
 *
 * <p>与 {@code GET /order/reconciler} 的分工：那个扫一批、有窗口与截断、默认读缓存；
 * 这个问一张、不截断、不缓存——客服拿着一个订单号来问，要的是「此刻这一单」而不是「上一轮那批里的这一单」
 * （见 {@code docs/design/order-deduct-check.md} 第 4 节）。</p>
 */
@Slf4j
@RestController
@RequestMapping("order")
public class OrderDeductCheckController {

    private final OrderDeductChecker checker;

    public OrderDeductCheckController(OrderDeductChecker checker) {
        this.checker = checker;
    }

    /**
     * 这一张单扣了没。
     *
     * <p>路径变量声明成 {@code String} 再交给 checker 转：{@code /order/abc/deduct} 应当回 400 参数错误，
     * 交给 Spring 直接转 {@code Integer} 会抛 500 级别的类型转换异常。</p>
     *
     * @param id 订单主键
     * @return 200 结论（`status` 闭集）/ 400 id 非法 / 404 订单不存在 / 503 库存服务查不动
     */
    @GetMapping(path = "/{id}/deduct")
    public Result deduct(@PathVariable("id") String id) {
        log.debug("OrderDeductCheckController deduct ...... id={}", id);
        return Result.builder().code(Result.SUCCESS_CODE).message("ok")
                .data(checker.check(parse(id))).build();
    }

    private Integer parse(String id) {
        try {
            return Integer.valueOf(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
