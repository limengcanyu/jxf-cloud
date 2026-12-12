package com.spring.cloud.order.service.controller;

import com.alibaba.fastjson2.JSONObject;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.order.service.dto.PlaceOrderRequest;
import com.spring.cloud.order.service.service.OrderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
@RestController
@RequestMapping("order")
public class OrderController {

    @Autowired
    private OrderService orderService;

    /**
     * http://localhost:8082/helloOrder
     *
     * @return
     */
    @RequestMapping("/helloOrder")
    public String helloOrder() {
        log.debug("call helloOrder ================");
        return "hello order";
    }

    /**
     * http://localhost:8082/getUserOrders
     *
     * @return
     */
    @RequestMapping("/getUserOrders")
    public String getUserOrders(@RequestBody Map<String, Object> map) {
        log.debug("call getUserOrders ================ param map: {}", JSONObject.toJSONString(map));

        try {
            TimeUnit.SECONDS.sleep(new Random().nextInt(5));
        } catch (InterruptedException e) {
            log.warn("获取用户订单被中断", e);
            Thread.currentThread().interrupt();
        }

        return "user orders";
    }

    /**
     * 下单：插入订单表、扣减库存，模拟回滚
     *
     * @return
     */
    @RequestMapping("/placeOrder/commit")
    public Result placeOrderCommit() {
        return orderService.placeOrder(demoRequest("product-1"));
    }

    /**
     * 下单：插入订单表、扣减库存，模拟回滚
     *
     * @return
     */
    @RequestMapping("/placeOrder/rollback")
    public Result placeOrderRollback() {
        // product-2 扣库存时模拟了一个业务异常,
        return orderService.placeOrder(demoRequest("product-2"));
    }

    /**
     * 下单（幂等）。{@code requestNo} 由调用方生成，重复提交返回原订单、不重复扣库存。
     *
     * <p>只有 POST：老接口 {@code GET /order/placeOrder?userId=…} 没有幂等键，重发就多下一单，
     * 已删除（见 {@code docs/design/order-idempotent.md} 第 5 节）。</p>
     *
     * @param request 请求体，声明为可选，缺体也走 service 校验，保证错误体始终是 {@code Result}
     */
    @PostMapping("/placeOrder")
    public Result placeOrder(@RequestBody(required = false) PlaceOrderRequest request) {
        return orderService.placeOrder(request);
    }

    /**
     * 演示端点每次生成新号：它们本来就用来手工看 Seata 回滚，不该被幂等挡住。
     */
    private PlaceOrderRequest demoRequest(String commodityCode) {
        return new PlaceOrderRequest("demo-" + UUID.randomUUID(), "1", commodityCode, 1);
    }

    /**
     * 下单：插入订单表、增积分，模拟回滚
     *
     * @return
     */
    @RequestMapping("/placePoint/commit")
    public Result placePointCommit() {
        return orderService.placePoint("1", "point-1", 1);
    }

    /**
     * 下单：插入订单表、增积分，模拟回滚
     *
     * @return
     */
    @RequestMapping("/placePoint/rollback")
    public Result placePointRollback() {
        // point-2 扣库存时模拟了一个业务异常,
        return orderService.placePoint("1", "point-2", 1);
    }

}
