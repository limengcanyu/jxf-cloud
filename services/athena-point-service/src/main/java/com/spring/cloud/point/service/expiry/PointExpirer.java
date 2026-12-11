package com.spring.cloud.point.service.expiry;

import com.spring.cloud.point.service.expiry.PointExpireRepository.ExpiredLot;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 过期处理：一批一个事务，批次清零、写负流水、扣余额三步必须同生共死。
 *
 * <p>签名顺序是刻意的：先清批（乐观校验），再写流水（幂等键兜底），最后条件扣余额。
 * 余额不足时不硬扣——那说明账已经乱了，让事务回滚、记 ERROR 交给对账，过期任务不该成为新的破坏源。
 */
@Slf4j
public class PointExpirer {

    /**
     * 过期掉的积分总量。
     */
    public static final String EXPIRED_METRIC = "athena.point.expire.expired";

    /**
     * 处理失败的批次次数（余额不足、账户行缺失等）。
     */
    public static final String FAILED_METRIC = "athena.point.expire.failed";

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final PointExpireRepository repository;

    private final TransactionTemplate transactionTemplate;

    private final Counter expiredCounter;

    private final Counter failedCounter;

    private final int batchSize;

    public PointExpirer(PointExpireRepository repository, PlatformTransactionManager transactionManager,
                        MeterRegistry meterRegistry, int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("athena.point.expiry.batch-size 必须大于 0：" + batchSize);
        }
        this.repository = repository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.batchSize = batchSize;
        this.expiredCounter = Counter.builder(EXPIRED_METRIC)
                .description("已过期的积分总量")
                .register(meterRegistry);
        this.failedCounter = Counter.builder(FAILED_METRIC)
                .description("过期处理失败的批次数")
                .register(meterRegistry);
    }

    /**
     * 跑一轮：取一批到期批次，逐个处理。单批失败只影响自己，继续下一批。
     *
     * @return 成功处理的批次数
     */
    public int expireOnce() {
        List<ExpiredLot> lots = repository.findExpired(LocalDateTime.now(ZONE), batchSize);
        int done = 0;
        for (ExpiredLot lot : lots) {
            if (expireLot(lot)) {
                done++;
            }
        }
        if (!lots.isEmpty()) {
            log.info("积分过期一轮结束：到期 {} 批，处理成功 {} 批", lots.size(), done);
        }
        return done;
    }

    private boolean expireLot(ExpiredLot lot) {
        try {
            Boolean applied = transactionTemplate.execute(status -> {
                if (repository.clearLot(lot.id(), lot.remaining()) == 0) {
                    log.info("批次已被处理，跳过：lotId={}", lot.id());
                    return false;
                }
                if (!repository.insertFlow(lot.id(), lot.pointCode(), lot.remaining(),
                        LocalDateTime.now(ZONE))) {
                    // 流水已存在说明上一轮冲减过，回滚清零，保持两边一致
                    status.setRollbackOnly();
                    return false;
                }
                if (repository.deductBalance(lot.pointCode(), lot.remaining()) == 0) {
                    throw new IllegalStateException("余额不足以冲减到期批次：lotId=" + lot.id()
                            + ", pointCode=" + lot.pointCode() + ", remaining=" + lot.remaining());
                }
                return true;
            });
            if (Objects.equals(Boolean.TRUE, applied)) {
                expiredCounter.increment(lot.remaining());
                log.info("积分过期：lotId={}, pointCode={}, count={}", lot.id(), lot.pointCode(),
                        lot.remaining());
                return true;
            }
            return false;
        } catch (RuntimeException e) {
            failedCounter.increment();
            log.error("积分过期失败，已回滚，等待对账处理：lotId={}, pointCode={}, remaining={}, 原因={}",
                    lot.id(), lot.pointCode(), lot.remaining(), e.getMessage(), e);
            return false;
        }
    }
}
