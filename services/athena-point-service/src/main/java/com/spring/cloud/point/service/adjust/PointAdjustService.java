package com.spring.cloud.point.service.adjust;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRecorder;
import com.spring.cloud.point.service.adjust.PointAdjustRepository.StoredAdjust;
import com.spring.cloud.point.service.dto.PointAdjustRequest;
import com.spring.cloud.point.service.dto.PointAdjustResult;
import com.spring.cloud.point.service.dto.PointAdjustSummary;
import com.spring.cloud.point.service.dto.PointAdjustView;
import com.spring.cloud.point.service.lot.PointLotProperties;
import com.spring.cloud.point.service.lot.PointLotRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * 人工调账。两种模式，语义必须分开，否则修不好账：
 *
 * <ul>
 *   <li>{@code COMPENSATE}（业务补偿）：余额与流水同时变动同一个 delta。两边一起动，
 *       所以它**不改变**既有的余额-流水差额，只适用于账本来是平的、业务上需要补/扣分；</li>
 *   <li>{@code REPAIR}（对账修复）：以流水为准重算余额，只改余额、不写流水，差额被清零。
 *       账户行不存在时直接按流水合计建行，孤儿流水也随之消失。</li>
 * </ul>
 *
 * <p>不用 {@code @Transactional} 是因为「撞幂等键后要再查一次库」这件事在同一个事务里做不到——
 * 事务已经被标记 rollback-only，所以这里用 {@link TransactionTemplate} 显式控制事务边界。
 */
@Slf4j
@Service
public class PointAdjustService {

    /**
     * 调账结果计数，标签 {@code result=applied|duplicate|noop|rejected}。
     */
    public static final String ADJUST_METRIC = "athena.point.adjust";

    public static final String MODE_COMPENSATE = "COMPENSATE";

    public static final String MODE_REPAIR = "REPAIR";

    private static final int MAX_ADJUST_NO_LENGTH = 64;

    private static final int MAX_POINT_CODE_LENGTH = 64;

    private static final int MAX_REASON_LENGTH = 200;

    private static final int MAX_OPERATOR_LENGTH = 64;

    /**
     * 单次调账绝对值上限，防手滑多打一个零。
     */
    private static final int MAX_ADJUST_ABS = 1_000_000;

    private static final int DEFAULT_ADJUST_LIMIT = 20;

    private static final int MAX_ADJUST_LIMIT = 100;

    private final PointAdjustRepository repository;

    private final PointIdempotencyConflictRecorder conflictRecorder;

    private final PointLotRepository lotRepository;

    private final PointLotProperties lotProperties;

    private final TransactionTemplate transactionTemplate;

    private final Counter appliedCounter;

    private final Counter duplicateCounter;

    private final Counter noopCounter;

    private final Counter rejectedCounter;

    private final Counter reusedCounter;

    public PointAdjustService(PointAdjustRepository repository, PointLotRepository lotRepository,
                              PointLotProperties lotProperties, PlatformTransactionManager transactionManager,
                              PointIdempotencyConflictRecorder conflictRecorder, MeterRegistry meterRegistry) {
        this.repository = repository;
        this.lotRepository = lotRepository;
        this.conflictRecorder = conflictRecorder;
        this.lotProperties = lotProperties;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.appliedCounter = counter(meterRegistry, "applied");
        this.duplicateCounter = counter(meterRegistry, "duplicate");
        this.noopCounter = counter(meterRegistry, "noop");
        this.rejectedCounter = counter(meterRegistry, "rejected");
        this.reusedCounter = counter(meterRegistry, "reused");
    }

    /**
     * 执行一次调账。同一 {@code adjustNo} 重复调用返回首次结果，{@code applied=false}。
     */
    public PointAdjustResult adjust(PointAdjustRequest request) {
        PointAdjustRequest req;
        try {
            req = validate(request);
        } catch (ApiException e) {
            rejectedCounter.increment();
            throw e;
        }

        StoredAdjust existing = repository.findStored(req.adjustNo());
        if (existing != null) {
            ensureSameAdjust(existing, req);
            duplicateCounter.increment();
            log.info("调账幂等命中，未改动：adjustNo={}, balanceAfter={}",
                    req.adjustNo(), existing.result().balanceAfter());
            return existing.result();
        }

        PointAdjustResult result;
        try {
            result = Objects.requireNonNull(transactionTemplate.execute(status -> apply(req)));
        } catch (DuplicateKeyException e) {
            // 并发同号请求：对方先提交，余额随其事务一起回滚，这里只需把已提交的结果返给调用方
            StoredAdjust concurrent = repository.findStored(req.adjustNo());
            if (concurrent == null) {
                throw e;
            }
            // 并发窗口里塞进不同参数，同样不能静默回放
            ensureSameAdjust(concurrent, req);
            duplicateCounter.increment();
            log.info("调账并发同号，返回已提交结果：adjustNo={}", req.adjustNo());
            return concurrent.result();
        } catch (ApiException e) {
            rejectedCounter.increment();
            throw e;
        }

        if (result.applied()) {
            appliedCounter.increment();
        } else {
            noopCounter.increment();
        }
        return result;
    }

    /**
     * 查某账户的调账记录，键集分页。多查一条来判断 {@code hasMore}，不做 COUNT。
     *
     * @param pointCode 积分账户，必填
     * @param limit     单页条数，null 取 20，范围 1~100
     * @param beforeId  游标，只返回 {@code id < beforeId}；首页传 null
     */
    public PointAdjustSummary adjusts(String pointCode, Integer limit, Long beforeId) {
        String code = requireText(pointCode, "pointCode", MAX_POINT_CODE_LENGTH);
        int size = limit == null ? DEFAULT_ADJUST_LIMIT : limit;
        if (size < 1 || size > MAX_ADJUST_LIMIT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "limit 取值范围 1~" + MAX_ADJUST_LIMIT);
        }
        if (beforeId != null && beforeId <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "beforeId 必须为正整数");
        }
        List<PointAdjustView> rows = repository.recentAdjusts(code, beforeId, size + 1);
        boolean hasMore = rows.size() > size;
        if (hasMore) {
            rows = new ArrayList<>(rows.subList(0, size));
        }
        return new PointAdjustSummary(code, rows, hasMore);
    }

    private PointAdjustResult apply(PointAdjustRequest request) {
        return MODE_REPAIR.equals(request.mode()) ? applyRepair(request) : applyCompensate(request);
    }

    private PointAdjustResult applyCompensate(PointAdjustRequest request) {
        Integer current = repository.lockBalance(request.pointCode());
        int before = current == null ? 0 : current;
        long after = (long) before + request.count();
        if (after < 0) {
            throw new ApiException(HttpStatus.CONFLICT,
                    "积分余额不足：当前 " + before + "，本次变动 " + request.count());
        }
        checkUpperBound(after);
        PointAdjustResult result = new PointAdjustResult(request.adjustNo(), request.pointCode(),
                request.count(), before, (int) after, true);
        // 顺序：改余额 → 写审计 → 写流水，同一事务，任一步失败全部回滚
        repository.saveBalance(request.pointCode(), (int) after);
        repository.insertAdjust(result, MODE_COMPENSATE, request.reason(), request.operator());
        repository.insertFlow(request.adjustNo(), request.pointCode(), request.count());
        // 余额动了批次也得动，否则「余额 = 批次合计」当场失衡：加分建批（按 ttl），扣分先到期先扣
        if (request.count() > 0) {
            lotRepository.insertCreditLot(request.pointCode(), "point-adjust:" + request.adjustNo(),
                    request.count(), lotProperties.getTtl());
        } else {
            lotRepository.consumeFifo(request.pointCode(), -request.count());
        }
        log.info("积分调账[补偿]：adjustNo={}, pointCode={}, count={}, before={}, after={}, operator={}, reason={}",
                request.adjustNo(), request.pointCode(), request.count(), before, after,
                request.operator(), request.reason());
        return result;
    }

    /**
     * 以流水为准重算余额。不写流水：写了等于两边一起动，差额还是原来的差额。
     */
    private PointAdjustResult applyRepair(PointAdjustRequest request) {
        Integer current = repository.lockBalance(request.pointCode());
        int before = current == null ? 0 : current;
        int flowTotal = repository.flowTotal(request.pointCode());
        if (before == flowTotal) {
            log.info("积分调账[修复]：账已平，无需改动：adjustNo={}, pointCode={}, balance={}",
                    request.adjustNo(), request.pointCode(), before);
            return new PointAdjustResult(request.adjustNo(), request.pointCode(), 0, before, before, false);
        }
        PointAdjustResult result = new PointAdjustResult(request.adjustNo(), request.pointCode(),
                flowTotal - before, before, flowTotal, true);
        repository.saveBalance(request.pointCode(), flowTotal);
        repository.insertAdjust(result, MODE_REPAIR, request.reason(), request.operator());
        // 余额按流水重算后，批次合计也要跟着对齐，否则对账第三条检查会立刻把这条修复记成新差异
        alignLots(request.pointCode(), request.adjustNo(), flowTotal);
        log.info("积分调账[修复]：adjustNo={}, pointCode={}, before={}, after={}, diff={}, operator={}, reason={}",
                request.adjustNo(), request.pointCode(), before, flowTotal, flowTotal - before,
                request.operator(), request.reason());
        return result;
    }

    /**
     * 把批次合计对齐到 {@code target}。多出来的批次先到期先扣掉，不够的补一个永不过期批次。
     *
     * <p>补的批次用 {@code point-repair:<adjustNo>} 做幂等键：调账审计表的唯一键保证只会补一次。
     */
    private void alignLots(String pointCode, String adjustNo, int target) {
        int lotTotal = lotRepository.lotTotal(pointCode);
        int delta = target - lotTotal;
        if (delta == 0) {
            return;
        }
        if (delta > 0) {
            lotRepository.insertPermanentLot(pointCode, "point-repair:" + adjustNo, delta);
            log.info("积分调账[修复] 补批次：pointCode={}, count={}", pointCode, delta);
        } else {
            lotRepository.consumeFifo(pointCode, -delta);
            log.info("积分调账[修复] 消批次：pointCode={}, count={}", pointCode, -delta);
        }
    }

    private void checkUpperBound(long after) {
        if (after > Integer.MAX_VALUE) {
            throw new ApiException(HttpStatus.CONFLICT, "积分余额超出上限：" + after);
        }
    }

    /**
     * 同一个 {@code adjustNo} 必须是同一笔账：账户相同，模式相同，补偿模式下金额也相同。
     *
     * <p>老行（库里 {@code mode} 为 NULL）只比账户：那时存的 {@code count} 在 REPAIR 下是差额，
     * 拿它跟申请值比会误伤一次合法重试。</p>
     */
    private void ensureSameAdjust(StoredAdjust stored, PointAdjustRequest request) {
        PointAdjustResult found = stored.result();
        boolean same = Objects.equals(found.pointCode(), request.pointCode());
        if (same && stored.mode() != null) {
            same = stored.mode().equals(request.mode())
                    && (!MODE_COMPENSATE.equals(request.mode()) || found.count() == request.count());
        }
        if (!same) {
            reusedCounter.increment();
            conflictRecorder.record(PointIdempotencyConflictRecorder.KIND_ADJUST, request.adjustNo(),
                    found.pointCode(), found.count(), request.pointCode(), request.count());
            throw new ApiException(HttpStatus.CONFLICT,
                    "同一个 adjustNo 之前调的是另一笔（账户、模式或金额不同），请换一个 adjustNo");
        }
    }

    private PointAdjustRequest validate(PointAdjustRequest request) {
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        String adjustNo = requireText(request.adjustNo(), "adjustNo", MAX_ADJUST_NO_LENGTH);
        String pointCode = requireText(request.pointCode(), "pointCode", MAX_POINT_CODE_LENGTH);
        String reason = requireText(request.reason(), "reason", MAX_REASON_LENGTH);
        String operator = requireText(request.operator(), "operator", MAX_OPERATOR_LENGTH);
        String mode = StringUtils.hasText(request.mode())
                ? request.mode().trim().toUpperCase(Locale.ROOT) : MODE_COMPENSATE;
        if (!MODE_COMPENSATE.equals(mode) && !MODE_REPAIR.equals(mode)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "mode 只能是 COMPENSATE 或 REPAIR");
        }
        Integer count = request.count();
        if (MODE_REPAIR.equals(mode)) {
            if (count != null && count != 0) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "REPAIR 模式不接受 count，差额由流水重算");
            }
            return new PointAdjustRequest(adjustNo, pointCode, 0, mode, reason, operator);
        }
        if (count == null || count == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 不能为 0");
        }
        if (Math.abs((long) count) > MAX_ADJUST_ABS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 绝对值不能超过 " + MAX_ADJUST_ABS);
        }
        return new PointAdjustRequest(adjustNo, pointCode, count, mode, reason, operator);
    }

    private String requireText(String value, String field, int maxLength) {
        if (!StringUtils.hasText(value)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, field + " 不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new ApiException(HttpStatus.BAD_REQUEST, field + " 最长 " + maxLength + " 个字符");
        }
        return trimmed;
    }

    private Counter counter(MeterRegistry registry, String result) {
        return Counter.builder(ADJUST_METRIC)
                .description("人工调账次数")
                .tag("result", result)
                .register(registry);
    }
}
