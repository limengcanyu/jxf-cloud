package com.spring.cloud.common.message.store;

import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.model.OutboxStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本地消息存储 SPI：只关心「写入」「抢占」「标记结果」三件事。
 * <p>
 * 抢占必须是原子的，否则多实例会重复投递同一条消息。
 * <p>
 * 最后三个方法服务于死信重投管理端点，声明为 {@code default} 并默认抛
 * {@link UnsupportedOperationException}：只用投递能力的老实现不必跟着改，端点会降级为「不支持」。
 */
public interface OutboxStore {

    /**
     * 写入一条待投递消息，与业务写库共用同一个本地事务。
     */
    void save(OutboxMessage message);

    /**
     * 抢占一批待投递消息：把命中的记录置为 SENDING 并返回。
     * <p>
     * 命中条件为「PENDING 且 next_retry_at 已到」或「SENDING 且 updated_at 早于 lockTimeout」。
     */
    List<OutboxMessage> claim(String owner, Instant now, Duration lockTimeout, int limit);

    /**
     * 标记投递成功。
     */
    void markSent(Long id, Instant now);

    /**
     * 标记一次失败但未耗尽重试：次数加一，回到 PENDING 并推迟下次时间。
     */
    void markRetry(Long id, String error, Instant nextRetryAt, Instant now);

    /**
     * 标记重试耗尽，转 FAILED 死信。
     */
    void markDead(Long id, String error, Instant now);

    /**
     * 按业务消息 ID 查询，主要给测试与排查用。
     */
    Optional<OutboxMessage> findByMessageId(String messageId);

    /**
     * 按状态统计条数，供管理端点概览与监控指标使用。未出现的状态返回 0，而不是缺键。
     */
    default Map<OutboxStatus, Long> countByStatus() {
        throw new UnsupportedOperationException("当前 OutboxStore 实现不支持状态统计");
    }

    /**
     * 取最近的死信，按 updated_at 倒序，最多 {@code limit} 条。
     */
    default List<OutboxMessage> findDead(int limit) {
        throw new UnsupportedOperationException("当前 OutboxStore 实现不支持死信查询");
    }

    /**
     * 把指定消息从 FAILED 拉回 PENDING，返回实际影响行数；不是 FAILED 的记录不动。
     */
    default int replayDead(Collection<String> messageIds, Instant now) {
        throw new UnsupportedOperationException("当前 OutboxStore 实现不支持死信重投");
    }

    /**
     * 统计「滞留」条数：{@code PENDING} 最后动作早于 {@code pendingBefore}、
     * {@code SENDING} 最后动作早于 {@code sendingBefore}。未出现的状态返回 0。
     * <p>
     * 用 {@code updated_at} 而不是 {@code next_retry_at}：退避中的行 {@code next_retry_at} 在未来是正常的，
     * 只有「最后一次有人碰它」的时间能说明它是不是卡住了。
     */
    default Map<OutboxStatus, Long> countStale(Instant pendingBefore, Instant sendingBefore) {
        throw new UnsupportedOperationException("当前 OutboxStore 实现不支持滞留统计");
    }

    /**
     * 最老死信的 {@code updated_at}，没有死信时返回空。巡检拿它算「死信滞留了多久」。
     */
    default Optional<Instant> oldestDeadUpdatedAt() {
        throw new UnsupportedOperationException("当前 OutboxStore 实现不支持死信时间查询");
    }
}
