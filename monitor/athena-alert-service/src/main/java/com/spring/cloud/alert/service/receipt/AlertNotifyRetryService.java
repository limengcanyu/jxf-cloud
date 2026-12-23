package com.spring.cloud.alert.service.receipt;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 通知重投：抢一批到期的，发，成功删行，失败排下一次，到上限转死信。
 *
 * <p>首发失败入队由 {@link AlertWebhookNotifier} 负责；这边只管已经入队的。</p>
 *
 * <p>由 {@link AlertNotifyConfiguration} 手工装配而不是 {@code @Service}：{@code AlertNotifyProperties.Retry}
 * 是配置对象的内部类，不是独立 bean，构造器注入会拿不到。</p>
 */
@Slf4j
public class AlertNotifyRetryService {

    static final String CHANNEL = "webhook";

    static final int DEFAULT_LIMIT = 50;

    static final int MAX_LIMIT = 200;

    private final AlertNotifyRetryRepository repository;

    private final AlertWebhookNotifier notifier;

    private final AlertReceiptMetrics metrics;

    private final AlertNotifyProperties.Retry config;

    /**
     * 定时线程与手工触发（{@code POST /alert/notify/retries/run}）共用这把锁，撞上时后来者拿到
     * {@code skipped=true}，不排队。
     */
    final ReentrantLock roundLock = new ReentrantLock();

    private final AtomicInteger lastSent = new AtomicInteger();

    private final AtomicInteger lastFailed = new AtomicInteger();

    private final AtomicInteger lastDead = new AtomicInteger();

    public AlertNotifyRetryService(AlertNotifyRetryRepository repository, AlertWebhookNotifier notifier,
                                   AlertReceiptMetrics metrics, AlertNotifyProperties.Retry config,
                                   MeterRegistry registry) {
        if (config.getBatchSize() < 1) {
            throw new IllegalStateException("athena.alert.notify.retry.batch-size 必须 >= 1：" + config.getBatchSize());
        }
        if (config.getClaimLease() == null || config.getClaimLease().isZero() || config.getClaimLease().isNegative()) {
            throw new IllegalStateException("athena.alert.notify.retry.claim-lease 必须为正：" + config.getClaimLease());
        }
        this.repository = repository;
        this.notifier = notifier;
        this.metrics = metrics;
        this.config = config;
        Gauge.builder("athena.alert.notify.retry.pending", this, AlertNotifyRetryService::pendingOrNaN)
                .description("待重投的告警通知条数")
                .strongReference(true)
                .register(registry);
        Gauge.builder("athena.alert.notify.retry.dead", this, AlertNotifyRetryService::deadOrNaN)
                .description("放弃重发的告警通知条数（转死信）")
                .strongReference(true)
                .register(registry);
    }

    /**
     * 跑一轮。{@code retry.enabled=false} 时不做任何事（退回「失败只记账」）。
     */
    RunResult runOnce() {
        if (!config.isEnabled()) {
            return RunResult.skip();
        }
        if (!roundLock.tryLock()) {
            log.info("已有重投轮次在跑，本次跳过");
            return RunResult.skip();
        }
        long start = System.nanoTime();
        int sent = 0;
        int failed = 0;
        int dead = 0;
        try {
            List<AlertNotifyRetryRecord> due = repository.claimDue(Instant.now(), config.getClaimLease(),
                    config.getBatchSize());
            for (AlertNotifyRetryRecord record : due) {
                AlertWebhookNotifier.SendResult result = notifier.send(record.payload(), record.attempts());
                Instant now = Instant.now();
                if (result.sent()) {
                    repository.deleteSent(record.id());
                    metrics.retry("sent");
                    sent++;
                    continue;
                }
                int attempts = record.attempts() + 1;
                if (attempts >= config.getMaxAttempts()) {
                    repository.markDead(record.id(), attempts, result.error(), now);
                    metrics.retry("exhausted");
                    dead++;
                    log.warn("告警通知重投到上限，转死信：id={}, fingerprint={}, kind={}, attempts={}, 原因：{}",
                            record.id(), record.fingerprint(), record.kind(), attempts, result.error());
                } else {
                    repository.markRetry(record.id(), attempts,
                            now.plus(AlertNotifyRetryBackoff.delay(config, attempts)), result.error(), now);
                    metrics.retry("failed");
                    failed++;
                }
            }
            return RunResult.of(sent, failed, dead, elapsedMillis(start));
        } catch (Exception e) {
            metrics.retry("failed");
            log.error("告警通知重投本轮失败（表未建或数据库不可用时会出现）：{}", e.getMessage(), e);
            return RunResult.of(sent, failed, dead, elapsedMillis(start));
        } finally {
            lastSent.set(sent);
            lastFailed.set(failed);
            lastDead.set(dead);
            roundLock.unlock();
        }
    }

    public List<AlertNotifyRetryRecord> list(String status, Integer limit) {
        return repository.find(statusOf(status), clamp(limit));
    }

    /**
     * 死信回到待发。找不到抛 404、不是死信抛 409——两者含义不同，值班要能分清「没这条」和「这条还没死」。
     */
    public ReplayResult replay(long id) {
        Instant now = Instant.now();
        if (repository.markForReplay(id, now) > 0) {
            metrics.retry("replayed");
            return new ReplayResult(id, Instant.now());
        }
        repository.findById(id).orElseThrow(
                () -> new AlertReceiptException("404", "没有这条重投记录：" + id));
        throw new AlertReceiptException("409", "只有 DEAD 的通知能 replay：" + id);
    }

    public Map<String, Integer> counts() {
        return repository.countByStatus();
    }

    public int lastSent() {
        return lastSent.get();
    }

    public int lastFailed() {
        return lastFailed.get();
    }

    public int lastDead() {
        return lastDead.get();
    }

    public boolean inFlight() {
        return roundLock.isLocked();
    }

    public boolean enabled() {
        return config.isEnabled();
    }

    public int maxAttempts() {
        return config.getMaxAttempts();
    }

    public Duration interval() {
        return config.getInterval();
    }

    private double pendingOrNaN() {
        return countOrNaN(AlertNotifyRetryRecord.PENDING);
    }

    private double deadOrNaN() {
        return countOrNaN(AlertNotifyRetryRecord.DEAD);
    }

    /**
     * 查库失败给 NaN 而不是 0：0 会被规则读成「没有积压 / 没有死信」，是最危险的误读。
     */
    private double countOrNaN(String status) {
        try {
            return repository.countByStatus().getOrDefault(status, 0);
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    private static String statusOf(String status) {
        if (status == null || status.isBlank()) {
            return AlertNotifyRetryRecord.PENDING;
        }
        String upper = status.trim().toUpperCase();
        if (!AlertNotifyRetryRecord.PENDING.equals(upper) && !AlertNotifyRetryRecord.DEAD.equals(upper)) {
            throw new AlertReceiptException("400", "status 只支持 pending / dead：" + status);
        }
        return upper;
    }

    private static int clamp(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    private static long elapsedMillis(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }

    /**
     * @param skipped        是否被开关或锁挡下、什么都没做
     * @param sent           本轮发出去并删掉的行数
     * @param failed         本轮失败且已排下一次的行数
     * @param dead           本轮失败并转到死信的行数
     * @param durationMillis 本轮墙钟耗时（毫秒），跳过时为 0
     */
    public record RunResult(boolean skipped, int sent, int failed, int dead, long durationMillis) {

        static RunResult skip() {
            return new RunResult(true, 0, 0, 0, 0);
        }

        static RunResult of(int sent, int failed, int dead, long durationMillis) {
            return new RunResult(false, sent, failed, dead, durationMillis);
        }
    }

    public record ReplayResult(long id, Instant replayedAt) {
    }
}
