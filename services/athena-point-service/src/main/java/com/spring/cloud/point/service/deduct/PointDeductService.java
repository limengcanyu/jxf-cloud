package com.spring.cloud.point.service.deduct;

import com.spring.cloud.common.exception.ApiException;
import com.spring.cloud.point.service.conflict.PointIdempotencyConflictRecorder;
import com.spring.cloud.point.service.deduct.PointDeductRepository.DeductedFlow;
import com.spring.cloud.point.service.dto.PointDeductRequest;
import com.spring.cloud.point.service.dto.PointDeductResult;
import com.spring.cloud.point.service.lot.PointLotRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * 积分扣减：先写负数流水拿幂等，再做条件扣减。
 *
 * <p>余额是否够由 {@code WHERE count >= ?} 在数据库里判定，不做「先查余额再判断」——
 * 两个并发请求都读到 60 时，各自扣 60 会把余额扣成负数。
 */
@Slf4j
@Service
public class PointDeductService {

    /**
     * 扣减结果计数，标签 {@code result=applied|duplicate|insufficient|rejected}。
     */
    public static final String DEDUCT_METRIC = "athena.point.deduct";

    private static final int MAX_DEDUCT_NO_LENGTH = 64;

    private static final int MAX_POINT_CODE_LENGTH = 64;

    /**
     * 单次扣减上限，与调账保持一致，防手滑多打一个零。
     */
    private static final int MAX_DEDUCT = 1_000_000;

    private final PointDeductRepository repository;

    private final PointLotRepository lotRepository;

    private final PointIdempotencyConflictRecorder conflictRecorder;

    private final TransactionTemplate transactionTemplate;

    private final Counter appliedCounter;

    private final Counter duplicateCounter;

    private final Counter insufficientCounter;

    private final Counter rejectedCounter;

    private final Counter reusedCounter;

    public PointDeductService(PointDeductRepository repository, PointLotRepository lotRepository,
                              PlatformTransactionManager transactionManager,
                              PointIdempotencyConflictRecorder conflictRecorder, MeterRegistry meterRegistry) {
        this.repository = repository;
        this.lotRepository = lotRepository;
        this.conflictRecorder = conflictRecorder;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.appliedCounter = counter(meterRegistry, "applied");
        this.duplicateCounter = counter(meterRegistry, "duplicate");
        this.insufficientCounter = counter(meterRegistry, "insufficient");
        this.rejectedCounter = counter(meterRegistry, "rejected");
        this.reusedCounter = counter(meterRegistry, "reused");
    }

    /**
     * 执行一次扣减。同一 {@code deductNo} 重复调用只扣一次，第二次 {@code applied=false}。
     */
    public PointDeductResult deduct(PointDeductRequest request) {
        PointDeductRequest req;
        try {
            req = validate(request);
        } catch (ApiException e) {
            rejectedCounter.increment();
            throw e;
        }
        PointDeductResult result = executeOnce(req);
        if (result.applied()) {
            appliedCounter.increment();
        } else {
            duplicateCounter.increment();
        }
        return result;
    }

    /**
     * 跑一次扣减事务，撞上死锁就整体回滚再来一次。
     *
     * <p>死锁撞在幂等插入上时，语义上等于「另一个事务正在插同一条 message_id」：
     * 回滚后重试一次会拿到明确的重复键，走幂等分支返回 applied=false，
     * 而不是把一次重复请求报成 500。只重试一次——第二次还死锁说明是持续争用，
     * 继续重试只会把线程拖住。捕 {@link PessimisticLockingFailureException} 而不是
     * {@code CannotAcquireLockException}：MySQL 的 1213 与 Postgres 的 40P01 都是它的子类。
     */
    private PointDeductResult executeOnce(PointDeductRequest req) {
        try {
            return Objects.requireNonNull(transactionTemplate.execute(status -> apply(req)));
        } catch (PessimisticLockingFailureException e) {
            log.warn("扣减撞上锁冲突，事务已回滚，重试一次：deductNo={}, 原因={}",
                    req.deductNo(), e.getMostSpecificCause().getMessage());
            return Objects.requireNonNull(transactionTemplate.execute(status -> apply(req)));
        }
    }

    private PointDeductResult apply(PointDeductRequest request) {
        if (!repository.insertFlow(request.deductNo(), request.pointCode(), request.count(), request.orderId())) {
            DeductedFlow flow = repository.findDeductedFlow(request.deductNo());
            if (flow == null) {
                throw new IllegalStateException("扣减流水标记为重复却查不到：deductNo=" + request.deductNo());
            }
            // 键里装的是另一笔时，拿上次那条当答案是假重放（见 point-deduct-payload.md）：
            // orderId 不比——它是来源标注，不是身份
            if (!Objects.equals(flow.pointCode(), request.pointCode()) || flow.count() != request.count()) {
                reusedCounter.increment();
                conflictRecorder.record(PointIdempotencyConflictRecorder.KIND_DEDUCT, request.deductNo(),
                        flow.pointCode(), flow.count(), request.pointCode(), request.count());
                throw new ApiException(HttpStatus.CONFLICT,
                        "同一个 deductNo 之前扣的是另一笔（账户或数量不同），请换一个 deductNo");
            }
            log.info("扣减幂等命中，未改动：deductNo={}, pointCode={}, count={}",
                    request.deductNo(), flow.pointCode(), flow.count());
            return new PointDeductResult(request.deductNo(), flow.pointCode(), flow.count(),
                    repository.balance(flow.pointCode()), false);
        }
        // 先消耗批次再扣余额：批次只是记账颗粒度，够不够仍由 point_tbl 的条件更新裁决
        lotRepository.consumeFifo(request.pointCode(), request.count());
        if (repository.deductBalance(request.pointCode(), request.count()) == 0) {
            insufficientCounter.increment();
            throw new ApiException(HttpStatus.CONFLICT,
                    "积分余额不足：扣减 " + request.count() + "，当前 " + repository.balance(request.pointCode()));
        }
        int after = repository.balance(request.pointCode());
        log.info("积分扣减：deductNo={}, pointCode={}, count={}, after={}, orderId={}",
                request.deductNo(), request.pointCode(), request.count(), after, request.orderId());
        return new PointDeductResult(request.deductNo(), request.pointCode(), request.count(), after, true);
    }

    private PointDeductRequest validate(PointDeductRequest request) {
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "请求体不能为空");
        }
        String deductNo = requireText(request.deductNo(), "deductNo", MAX_DEDUCT_NO_LENGTH);
        String pointCode = requireText(request.pointCode(), "pointCode", MAX_POINT_CODE_LENGTH);
        Integer count = request.count();
        if (count == null || count < 1) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 必须为正数");
        }
        if (count > MAX_DEDUCT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "count 不能超过 " + MAX_DEDUCT);
        }
        return new PointDeductRequest(deductNo, pointCode, count, request.orderId());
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
        return Counter.builder(DEDUCT_METRIC)
                .description("积分扣减次数")
                .tag("result", result)
                .register(registry);
    }
}
