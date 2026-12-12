package com.spring.cloud.common.message.patrol;

import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.store.OutboxStore;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * outbox 补偿巡检：只读地问一句「有没有哪条消息已经超过合理时间还没动」。
 *
 * <p>它不是重投器。重投由 {@code POST /actuator/outbox} 由人决定——自动重投会把「发送端配错、
 * 永远发不出去」变成「每轮重试一遍再死一次」，日志翻倍而问题还在。巡检的职责是叫醒人。</p>
 */
@Slf4j
public class OutboxPatrol {

    private final OutboxStore outboxStore;

    private final OutboxPatrolMetrics metrics;

    private final Duration pendingStale;

    private final Duration sendingStale;

    /**
     * @param maxBackoff 退避上限：{@code pending-stale} 必须比它长，否则每次正常退避都会被误报
     * @param lockTimeout 僵死锁回收窗口：{@code sending-stale} 必须比它长，同理
     */
    public OutboxPatrol(OutboxStore outboxStore, OutboxPatrolMetrics metrics, Duration pendingStale,
                        Duration sendingStale, Duration maxBackoff, Duration lockTimeout) {
        if (pendingStale == null || pendingStale.compareTo(maxBackoff) <= 0) {
            throw new IllegalArgumentException("athena.reliable-message.patrol.pending-stale 必须大于 max-backoff "
                    + maxBackoff + "，否则正常退避会被误报：" + pendingStale);
        }
        if (sendingStale == null || sendingStale.compareTo(lockTimeout) <= 0) {
            throw new IllegalArgumentException("athena.reliable-message.patrol.sending-stale 必须大于 lock-timeout "
                    + lockTimeout + "，否则回收窗口内的正常锁定会被误报：" + sendingStale);
        }
        this.outboxStore = outboxStore;
        this.metrics = metrics;
        this.pendingStale = pendingStale;
        this.sendingStale = sendingStale;
    }

    /**
     * 跑一轮巡检。只读：不改状态、不重投、不删数据。
     */
    public void inspectOnce() {
        Instant now = Instant.now();
        Map<OutboxStatus, Long> stale = outboxStore.countStale(now.minus(pendingStale), now.minus(sendingStale));
        long pending = stale.getOrDefault(OutboxStatus.PENDING, 0L);
        long sending = stale.getOrDefault(OutboxStatus.SENDING, 0L);
        metrics.record(pending, sending);

        Optional<Instant> oldestDead = outboxStore.oldestDeadUpdatedAt();
        double deadAge = oldestDead.map(at -> (double) Duration.between(at, now).toSeconds()).orElse(0.0);
        metrics.recordDeadAge(deadAge);

        if (pending > 0) {
            log.warn("outbox 有 {} 条 PENDING 超过 {} 没被投递，检查 dispatch-enabled 与投递线程", pending,
                    pendingStale);
        }
        if (sending > 0) {
            log.warn("outbox 有 {} 条 SENDING 超过 {} 没被回收，检查 lock-timeout 与数据库时钟", sending,
                    sendingStale);
        }
        if (deadAge > 0) {
            log.warn("outbox 最老死信已滞留 {} 秒，需人工确认后重投：POST /actuator/outbox", (long) deadAge);
        }
    }
}
