package com.spring.cloud.point.service.conflict;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 冲突明细的写入口。
 *
 * <p>独立新事务（{@code REQUIRES_NEW}）：三个入口里有的是 {@code TransactionTemplate}、
 * 有的是方法级 {@code @Transactional}，冲突一旦抛出 409，外层事务整体回滚——
 * 明细写在原地会跟着一起没。</p>
 *
 * <p>写失败只记 {@code WARN}，绝不向上抛：明细是旁路证据，不能因为这张表满了就把本该 409 的请求
 * 变成 500，也不能让消费者卡住。</p>
 */
@Slf4j
@Component
public class PointIdempotencyConflictRecorder {

    public static final String KIND_DEDUCT = "DEDUCT";

    public static final String KIND_ADJUST = "ADJUST";

    public static final String KIND_CREDIT = "CREDIT";

    private final PointIdempotencyConflictRepository repository;

    private final TransactionTemplate transactionTemplate;

    private final PointConflictMetrics metrics;

    public PointIdempotencyConflictRecorder(PointIdempotencyConflictRepository repository,
                                            PlatformTransactionManager transactionManager,
                                            PointConflictMetrics metrics) {
        this.repository = repository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.metrics = metrics;
    }

    /**
     * 记一条冲突：{@code expected} 是库里那一笔，{@code actual} 是这次请求。
     */
    public void record(String kind, String bizKey, String expectedCode, int expectedCount,
                       String actualCode, int actualCount) {
        try {
            transactionTemplate.executeWithoutResult(status -> repository.insert(kind, bizKey, expectedCode,
                    expectedCount, actualCode, actualCount));
            metrics.recorded(kind);
        } catch (RuntimeException e) {
            metrics.failed();
            log.warn("冲突明细未写入：kind={}, bizKey={}, 已入账 {}/{}，本次 {}/{}",
                    kind, bizKey, expectedCode, expectedCount, actualCode, actualCount, e);
        }
    }
}
