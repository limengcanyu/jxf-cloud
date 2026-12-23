package com.spring.cloud.order.service.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.spring.cloud.common.dto.Result;
import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.order.service.dto.PlaceOrderRequest;
import com.spring.cloud.order.service.dto.PlaceOrderView;
import com.spring.cloud.order.service.entity.Order;
import com.spring.cloud.order.service.entity.OrderRequest;
import com.spring.cloud.order.service.event.OrderEventPublisher;
import com.spring.cloud.order.service.feign.PointFeignClient;
import com.spring.cloud.order.service.feign.StockFeignClient;
import com.spring.cloud.order.service.feign.dto.StockDeductCommand;
import com.spring.cloud.order.service.mapper.OrderMapper;
import com.spring.cloud.order.service.mapper.OrderRequestMapper;
import com.spring.cloud.order.service.metrics.OrderRejectionMetrics;
import com.spring.cloud.order.service.service.OrderService;
import io.seata.spring.annotation.GlobalTransactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Service
public class OrderServiceImpl extends ServiceImpl<OrderMapper, Order> implements OrderService {

    /**
     * 幂等键与用户、商品编码的业务长度上限。
     */
    private static final int MAX_TEXT_LENGTH = 64;

    /**
     * 单价，元。金额 = 单价 × 数量。
     */
    private static final BigDecimal UNIT_PRICE = new BigDecimal(5);

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /**
     * 这笔单走库存扣减。
     */
    private static final String KIND_STOCK = "STOCK";

    /**
     * 这笔单走积分入账，不扣库存——对账不能把它当成「有单没扣」。
     */
    private static final String KIND_POINT = "POINT";

    @Autowired
    private StockFeignClient stockFeignClient;

    @Autowired
    private PointFeignClient pointFeignClient;

    @Autowired
    private OrderMapper orderMapper;

    @Autowired
    private OrderRequestMapper orderRequestMapper;

    /**
     * 拒绝原因计数：和抛异常写在同一个分支里，不靠文案反解原因。
     */
    @Autowired
    private OrderRejectionMetrics rejectionMetrics;

    /**
     * 可选：可靠消息组件关掉时这里为 null，下单不受影响。
     */
    @Autowired(required = false)
    private OrderEventPublisher orderEventPublisher;

    @GlobalTransactional
    @Transactional(rollbackFor = Exception.class)
    @Override
    public Result placeOrder(PlaceOrderRequest request) {
        if (request == null) {
            throw reject(OrderRejectionMetrics.INVALID_BODY, "请求体不能为空");
        }
        String requestNo = requireText(request.requestNo(), "requestNo", OrderRejectionMetrics.INVALID_REQUEST_NO);
        String userId = requireText(request.userId(), "userId", OrderRejectionMetrics.INVALID_USER);
        String commodityCode = requireText(request.commodityCode(), "commodityCode",
                OrderRejectionMetrics.INVALID_COMMODITY);
        Integer count = request.count();
        if (count == null || count < 1) {
            throw reject(OrderRejectionMetrics.INVALID_COUNT, "count 必须是正整数");
        }

        if (!claim(requestNo)) {
            // 撞唯一键：这次请求之前已经受理过。只有参数一致才算「重发」——
            // 同一个键装了两笔不同的请求时，拿旧单当答案是假成功（见 order-idempotent-payload.md）
            return Result.builder().code(Result.SUCCESS_CODE).message("下单成功")
                    .data(replay(requestNo, userId, commodityCode, count)).build();
        }

        Order order = new Order().setUserId(userId).setCommodityCode(commodityCode).setCount(count)
                .setMoney(UNIT_PRICE.multiply(new BigDecimal(count))).setKind(KIND_STOCK);
        orderMapper.insert(order);
        requireSuccess(stockFeignClient.deduct(
                new StockDeductCommand(orderDeductNo(order), commodityCode, count)), true);

        // 回填订单号：重发时靠它找回原订单
        orderRequestMapper.update(null, new UpdateWrapper<OrderRequest>()
                .eq("request_no", requestNo)
                .set("order_id", order.getId()));
        publishOrderCreated(order);
        return Result.builder().code(Result.SUCCESS_CODE).message("下单成功")
                .data(PlaceOrderView.of(order, false)).build();
    }

    @GlobalTransactional
    @Transactional(rollbackFor = Exception.class)
    @Override
    public Result placePoint(String userId, String pointCode, Integer count) {
        BigDecimal orderMoney = new BigDecimal(count).multiply(UNIT_PRICE);
        Order order = new Order().setUserId(userId).setCommodityCode(pointCode).setCount(count)
                .setMoney(orderMoney).setKind(KIND_POINT);
        orderMapper.insert(order);
        Result result = requireSuccess(pointFeignClient.increase(pointCode, count), false);
        publishOrderCreated(order);
        return result;
    }

    /**
     * 抢占幂等键：插入成功返回 true；撞唯一键返回 false。
     *
     * <p>失败分支抛 409 / 503 时事务会连同这条记录一起回滚——库存不足不是「已经下过单」，
     * 补货后同一个 {@code requestNo} 必须还能重试。</p>
     */
    private boolean claim(String requestNo) {
        try {
            orderRequestMapper.insert(new OrderRequest()
                    .setRequestNo(requestNo)
                    .setCreatedAt(LocalDateTime.now(ZONE)));
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    /**
     * 重发：读出原订单原样返回；参数对不上就不是重发，是幂等键被复用了。
     *
     * <p>用 {@code FOR UPDATE} 做当前读——REPEATABLE READ 下事务快照在第一次读时就定了，
     * 等唯一键冲突返回时另一笔事务虽然已提交，普通 SELECT 仍可能看不见它。</p>
     */
    private PlaceOrderView replay(String requestNo, String userId, String commodityCode, Integer count) {
        OrderRequest recorded = orderRequestMapper.selectOne(new QueryWrapper<OrderRequest>()
                .eq("request_no", requestNo)
                .last("FOR UPDATE"));
        if (recorded == null || recorded.getOrderId() == null) {
            throw reject(HttpStatus.CONFLICT, OrderRejectionMetrics.IN_FLIGHT_CONFLICT,
                    "同一 requestNo 正在处理，请稍后重试");
        }
        Order order = orderMapper.selectById(recorded.getOrderId());
        if (order == null) {
            throw new IllegalStateException("幂等记录指向的订单不存在：" + recorded.getOrderId());
        }
        if (!sameRequest(order, userId, commodityCode, count)) {
            throw reject(HttpStatus.CONFLICT, OrderRejectionMetrics.REQUEST_NO_REUSED,
                    "同一个 requestNo 之前下的是另一笔（用户、商品或数量不同），请换一个 requestNo");
        }
        return PlaceOrderView.of(order, true);
    }

    /**
     * 同一个 requestNo 是否就是同一笔请求：比业务三要素，不比金额（金额是数量派生出来的）。
     */
    private boolean sameRequest(Order order, String userId, String commodityCode, Integer count) {
        return Objects.equals(order.getUserId(), userId)
                && Objects.equals(order.getCommodityCode(), commodityCode)
                && Objects.equals(order.getCount(), count);
    }

    /**
     * 用订单主键做库存扣减的幂等键：Seata 分支重试、Feign 超时重发打回同一个订单时，
     * 键相同，库存服务只会扣一次。
     *
     * <p>主键是自增列，{@code insert} 之后必须已回填；拿不到说明表定义或主键策略被改过，
     * 此时宁可失败也不要在没有幂等键的情况下扣库存。</p>
     */
    private String orderDeductNo(Order order) {
        if (order.getId() == null) {
            throw new IllegalStateException("订单主键未回填，无法生成库存扣减幂等键");
        }
        return "order-" + order.getId();
    }

    /**
     * 事件与订单写在同一个本地事务里：下游失败时 {@link #requireSuccess} 已抛异常，
     * 这里根本走不到，outbox 那行 INSERT 与订单一起回滚。
     */
    private void publishOrderCreated(Order order) {
        if (orderEventPublisher != null) {
            orderEventPublisher.orderCreated(order);
        }
    }

    /**
     * 下游返回非成功码（含熔断降级 503、超时 504）时抛 503，让本地事务一起回滚。
     *
     * <p>库存返回 409 是「库存不足」，属于业务结果（补货后同一个 requestNo 还能重试），
     * 与「下游不可用」分开计——混在一起，告警会同时被正常售罄和真故障触发。</p>
     */
    private Result requireSuccess(Result downstream, boolean stockDeduct) {
        if (downstream == null || !Result.SUCCESS_CODE.equals(downstream.getCode())) {
            String code = downstream == null ? "503" : downstream.getCode();
            String message = downstream == null ? "下游服务暂不可用，请稍后重试" : downstream.getMessage();
            boolean insufficient = stockDeduct && "409".equals(code);
            rejectionMetrics.record(insufficient
                    ? OrderRejectionMetrics.STOCK_INSUFFICIENT
                    : OrderRejectionMetrics.DOWNSTREAM_UNAVAILABLE);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, code, message);
        }
        return downstream;
    }

    /**
     * 记一次拒绝并返回要抛的异常：计数与抛出不分开写，避免以后加分支时漏计。
     */
    private ApiException reject(String reason, String message) {
        return reject(HttpStatus.BAD_REQUEST, reason, message);
    }

    private ApiException reject(HttpStatus status, String reason, String message) {
        rejectionMetrics.record(reason);
        return new ApiException(status, message);
    }

    private String requireText(String value, String field, String reason) {
        if (!StringUtils.hasText(value)) {
            throw reject(reason, field + " 不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > MAX_TEXT_LENGTH) {
            throw reject(reason, field + " 最长 " + MAX_TEXT_LENGTH + " 个字符");
        }
        return trimmed;
    }
}
