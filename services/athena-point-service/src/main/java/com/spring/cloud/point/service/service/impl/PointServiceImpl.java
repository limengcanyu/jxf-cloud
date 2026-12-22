package com.spring.cloud.point.service.service.impl;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRecorder;
import com.spring.cloud.point.service.credit.PointCreditRepository;
import com.spring.cloud.point.service.credit.PointCreditRepository.StoredFlow;
import com.spring.cloud.point.service.dto.PointFlowSummary;
import com.spring.cloud.point.service.dto.PointLotSummary;
import com.spring.cloud.point.service.dto.PointLotView;
import com.spring.cloud.point.service.entity.Point;
import com.spring.cloud.point.service.lot.PointLotProperties;
import com.spring.cloud.point.service.lot.PointLotRepository;
import com.spring.cloud.point.service.mapper.PointMapper;
import com.spring.cloud.point.service.service.PointService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author rock
 * @since 2022-07-29
 */
@Slf4j
@Service
public class PointServiceImpl extends ServiceImpl<PointMapper, Point> implements PointService {

    /**
     * 不传 limit 时返回的条数。
     */
    private static final int DEFAULT_FLOW_LIMIT = 20;

    /**
     * 单次最多返回多少条，防止一次把整个账户的流水拉走。
     */
    private static final int MAX_FLOW_LIMIT = 100;

    /**
     * 不传 limit 时返回的批次条数。
     */
    private static final int DEFAULT_LOT_LIMIT = 50;

    /**
     * 单次最多返回多少条批次。
     */
    private static final int MAX_LOT_LIMIT = 200;

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /**
     * 与 {@code point_flow.point_code} 字段长度保持一致。
     */
    private static final int MAX_POINT_CODE_LENGTH = 64;

    /**
     * 入账结果计数。三条闭集：{@code applied} 真入账、{@code duplicate} 同参重放、
     * {@code reused} 同一个 messageId 装了另一笔账（不入账，只报警）。
     */
    public static final String CREDIT_METRIC = "athena.point.credit";

    @Autowired
    private PointMapper pointMapper;

    @Autowired
    private PointCreditRepository pointCreditRepository;

    @Autowired
    private PointLotRepository pointLotRepository;

    @Autowired
    private PointLotProperties pointLotProperties;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private PointIdempotencyConflictRecorder conflictRecorder;

    @Override
    public void increase(String pointCode, int count) {
        if (pointCode.equals("point-2")) {
            throw new RuntimeException("异常: 模拟业务异常: point branch exception");
        }

        // 账户不存在时原来会 NPE（selectOne 拿到 null），改成 upsert 后首次调用自动建账户
        pointCreditRepository.increaseBalance(pointCode, count);
    }

    /**
     * 先插流水、再建批次、最后加余额，三件事在同一个本地事务里。
     * 流水撞唯一键说明这条消息已经入过账，直接返回 false，余额与批次一次都不会多改。
     * 建批与流水一一对应（{@code uk_lot_message}），批次剩余量之和随后与余额同步增长。
     */
    /**
     * 校验放在 service 层而不是 controller：不起 web 容器也能测到 400 的行为。
     * limit 越界直接拒绝，不静默截断——截断会让调用方以为拿到了全部流水。
     */
    @Override
    public PointFlowSummary flows(String pointCode, Integer limit) {
        if (!StringUtils.hasText(pointCode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "pointCode 不能为空");
        }
        String code = pointCode.trim();
        if (code.length() > MAX_POINT_CODE_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "pointCode 最长 " + MAX_POINT_CODE_LENGTH + " 个字符");
        }
        int size = limit == null ? DEFAULT_FLOW_LIMIT : limit;
        if (size < 1 || size > MAX_FLOW_LIMIT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "limit 取值范围 1~" + MAX_FLOW_LIMIT);
        }
        return new PointFlowSummary(code, pointCreditRepository.balance(code),
                pointCreditRepository.recentFlows(code, size));
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public boolean creditOnce(String messageId, String pointCode, int count, Integer orderId) {
        if (!pointCreditRepository.insertFlow(messageId, pointCode, count, orderId)) {
            ensureSameCredit(messageId, pointCode, count);
            return false;
        }
        pointLotRepository.insertCreditLot(pointCode, messageId, count, pointLotProperties.getTtl());
        pointCreditRepository.increaseBalance(pointCode, count);
        credit("applied");
        log.info("积分入账：messageId={}, pointCode={}, count={}, orderId={}, ttl={}",
                messageId, pointCode, count, orderId, pointLotProperties.getTtl());
        return true;
    }

    /**
     * 撞了 {@code uk_message_id} 之后确认「这次要记的和库里那笔是不是同一笔」。
     *
     * <p>不用抛异常：入口是 Kafka 消费者，抛出去就是重试必然失败、最后进死信，
     * 健康的消息也会被一条脏数据连坐。这里的选择是账不动、消费推进、问题留在指标和日志里。</p>
     *
     * <p>身份只比账户与数量；{@code orderId} 是来源标注，{@code messageId} 里已经带了它。</p>
     */
    private void ensureSameCredit(String messageId, String pointCode, int count) {
        Optional<StoredFlow> stored = pointCreditRepository.findFlow(messageId);
        if (stored.isEmpty()) {
            log.warn("流水撞了唯一键却读不到那一行，按重复消息跳过：messageId={}", messageId);
            credit("duplicate");
            return;
        }
        StoredFlow flow = stored.get();
        if (flow.pointCode().equals(pointCode) && flow.count() == count) {
            log.info("积分已入账，跳过重复消息：messageId={}, pointCode={}", messageId, pointCode);
            credit("duplicate");
            return;
        }
        conflictRecorder.record(PointIdempotencyConflictRecorder.KIND_CREDIT, messageId,
                flow.pointCode(), flow.count(), pointCode, count);
        credit("reused");
        log.warn("同一个 messageId 报了另一笔积分，未入账：messageId={}，已入账 pointCode={} count={}，"
                        + "本次 pointCode={} count={}",
                messageId, flow.pointCode(), flow.count(), pointCode, count);
    }

    private void credit(String result) {
        meterRegistry.counter(CREDIT_METRIC, "result", result).increment();
    }


    /**
     * 只读查询。批次排序与扣减顺序一致，调用方看到的第一条就是下一笔会被消耗的批。
     */
    @Override
    public PointLotSummary lots(String pointCode, Integer limit, Boolean includeExpired) {
        if (!StringUtils.hasText(pointCode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "pointCode 不能为空");
        }
        String code = pointCode.trim();
        if (code.length() > MAX_POINT_CODE_LENGTH) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "pointCode 最长 " + MAX_POINT_CODE_LENGTH + " 个字符");
        }
        int size = limit == null ? DEFAULT_LOT_LIMIT : limit;
        if (size < 1 || size > MAX_LOT_LIMIT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "limit 取值范围 1~" + MAX_LOT_LIMIT);
        }
        boolean withExpired = Boolean.TRUE.equals(includeExpired);
        LocalDateTime now = LocalDateTime.now(ZONE);
        List<PointLotView> views = pointLotRepository.lots(code, now, withExpired, size).stream()
                .map(lot -> new PointLotView(lot.messageId(), lot.count(), lot.remaining(),
                        lot.expireAt() == null ? null : TIME_FORMATTER.format(lot.expireAt()),
                        lot.createdAt() == null ? null : TIME_FORMATTER.format(lot.createdAt()),
                        lot.expireAt() != null && !lot.expireAt().isAfter(now)))
                .toList();
        LocalDateTime nextExpireAt = pointLotRepository.nextExpireAt(code, now);
        return new PointLotSummary(code,
                pointCreditRepository.balance(code),
                pointLotRepository.lotTotal(code),
                pointLotRepository.availableRemaining(code, now),
                pointLotRepository.availableLotCount(code, now),
                pointLotRepository.expiredRemaining(code, now),
                nextExpireAt == null ? null : TIME_FORMATTER.format(nextExpireAt),
                views);
    }
}
