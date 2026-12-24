package com.spring.cloud.order.service.reconcile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.dto.OrderDeductCheckView;
import com.spring.cloud.order.service.dto.OrderDeductCheckView.Status;
import com.spring.cloud.order.service.feign.StockFeignClient;
import com.spring.cloud.order.service.feign.dto.StockDeductQueryCommand;
import com.spring.cloud.order.service.feign.dto.StockDeductQueryView;
import com.spring.cloud.order.service.reconcile.OrderReconcileRepository.OrderRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;

import java.time.ZonedDateTime;
import java.util.List;

/**
 * 单张单的扣减结论：查订单行 → 拼幂等键 → 问库存侧那一个号。
 *
 * <p>幂等键是可推导的（{@code order-<id>}），所以这里不落表、不加缓存：答案全部现算。
 * 与对账的区别在于粒度与入口——对账扫一批、有截断、读缓存；这里问一张、不截断、不缓存
 * （见 {@code docs/design/order-deduct-check.md} 第 4 节）。</p>
 *
 * <p><b>查不动就不给结论</b>：库存服务降级、超时、返回非 0 时抛 503。把「不知道」写成
 * {@code DEDUCTED} 比报错危险得多——客服会照着一个假的「扣了」去回客户。</p>
 */
@Slf4j
public class OrderDeductChecker {

    /**
     * 积分腿的 {@code kind} 值。对账器只认 {@code STOCK}，这里要区分「不归库存管」与「历史单」。
     */
    private static final String KIND_POINT = "POINT";

    private final OrderReconcileRepository repository;

    private final StockFeignClient stockFeignClient;

    private final ObjectMapper objectMapper;

    public OrderDeductChecker(OrderReconcileRepository repository, StockFeignClient stockFeignClient,
                              ObjectMapper objectMapper) {
        this.repository = repository;
        this.stockFeignClient = stockFeignClient;
        this.objectMapper = objectMapper;
    }

    /**
     * 查一张单。
     *
     * @throws ApiException 400 id 非法 / 404 订单不存在 / 503 库存服务查不动
     */
    public OrderDeductCheckView check(Integer orderId) {
        if (orderId == null || orderId <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "订单 id 必须是正整数");
        }
        OrderRow order = repository.findById(orderId);
        if (order == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "订单不存在: " + orderId);
        }
        String deductNo = OrderReconciler.DEDUCT_NO_PREFIX + order.id();

        // 先分腿：不归库存管的单不能判「没扣」，那是误报
        if (KIND_POINT.equals(order.kind())) {
            return new OrderDeductCheckView(order.id(), deductNo, order.commodityCode(), order.count(),
                    Status.NOT_STOCK_ORDER, null, null, ZonedDateTime.now());
        }
        if (!OrderReconciler.KIND_STOCK.equals(order.kind())) {
            // kind 为空是加列之前的历史单；其他值说明这一列被写脏了。两种都判不了
            log.info("订单腿不明，不判扣减：orderId={}, kind={}", order.id(), order.kind());
            return new OrderDeductCheckView(order.id(), deductNo, order.commodityCode(), order.count(),
                    Status.UNKNOWN_KIND, null, null, ZonedDateTime.now());
        }

        StockDeductQueryView.Item item = queryStock(deductNo);
        if (item == null) {
            return new OrderDeductCheckView(order.id(), deductNo, order.commodityCode(), order.count(),
                    Status.MISSING_DEDUCT, null, null, ZonedDateTime.now());
        }
        if (item.count() == null || item.count() != order.count()) {
            return new OrderDeductCheckView(order.id(), deductNo, order.commodityCode(), order.count(),
                    Status.COUNT_MISMATCH, item.count(), item.ledgered(), ZonedDateTime.now());
        }
        Status status = item.ledgered() ? Status.DEDUCTED : Status.NOT_LEDGERED;
        return new OrderDeductCheckView(order.id(), deductNo, order.commodityCode(), order.count(),
                status, item.count(), item.ledgered(), ZonedDateTime.now());
    }

    /**
     * 问库存侧一个号。查不动就抛 503——半份答案比没有答案危险。
     */
    private StockDeductQueryView.Item queryStock(String deductNo) {
        Result result = stockFeignClient.queryDeducts(new StockDeductQueryCommand(List.of(deductNo)));
        if (result == null || !Result.SUCCESS_CODE.equals(result.getCode())) {
            String code = result == null ? "null" : result.getCode();
            String message = result == null ? "无响应" : result.getMessage();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "库存服务查不动（code=" + code + "，message=" + message + "），这一单没有结论");
        }
        StockDeductQueryView view = objectMapper.convertValue(result.getData(), StockDeductQueryView.class);
        if (view == null || view.items() == null) {
            return null;
        }
        for (StockDeductQueryView.Item item : view.items()) {
            if (deductNo.equals(item.deductNo())) {
                return item;
            }
        }
        return null;
    }
}
