package com.spring.cloud.common.message.admin;

import com.spring.cloud.common.message.archive.OutboxArchiveMetrics;
import com.spring.cloud.common.message.config.ReliableMessageProperties;
import com.spring.cloud.common.message.model.OutboxMessage;
import com.spring.cloud.common.message.model.OutboxStatus;
import com.spring.cloud.common.message.patrol.OutboxPatrolMetrics;
import com.spring.cloud.common.message.store.OutboxStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 死信管理端点，id 为 {@code outbox}，即 {@code /actuator/outbox}。
 * <p>
 * 读操作返回各状态条数与最近死信摘要（不含 payload）；写操作把指定的 FAILED 消息拉回 PENDING，
 * 由正常的扫描链路重新投递。默认不装配，要显式打开 {@code athena.reliable-message.admin.enabled}。
 */
@Slf4j
@Endpoint(id = "outbox")
public class OutboxAdminEndpoint {

    /**
     * 与 {@code JdbcOutboxStore} 的上限保持一致：一次最多 200 条。
     */
    private static final int MAX_LIMIT = 200;

    /**
     * 日志里最多打印的 messageId 个数，避免一次重投刷屏。
     */
    private static final int LOG_ID_LIMIT = 50;

    private final OutboxStore outboxStore;

    private final ReliableMessageProperties properties;

    /**
     * 巡检读数：巡检被关掉时为 {@code null}，概览里 {@code patrol} 就是 {@code null}。
     */
    private final ObjectProvider<OutboxPatrolMetrics> patrolMetrics;

    /**
     * 归档读数：归档默认关，没装时为 {@code null}。
     */
    private final ObjectProvider<OutboxArchiveMetrics> archiveMetrics;

    public OutboxAdminEndpoint(OutboxStore outboxStore, ReliableMessageProperties properties,
                               ObjectProvider<OutboxPatrolMetrics> patrolMetrics,
                               ObjectProvider<OutboxArchiveMetrics> archiveMetrics) {
        this.outboxStore = outboxStore;
        this.properties = properties;
        this.patrolMetrics = patrolMetrics;
        this.archiveMetrics = archiveMetrics;
    }

    /**
     * 概览：各状态计数 + 最近死信摘要 + 巡检与归档读数。
     * <p>
     * 存储实现不支持统计时返回 {@code supported=false}，而不是 500。
     * <p>
     * {@code patrol}、{@code archive} 为 {@code null} 表示对应组件没装配（巡检被关掉 / 归档没开），
     * 不是「读数是 0」——这两件事必须能分清。读数是上一轮的快照，最多滞后一个 interval。
     */
    @ReadOperation
    public Overview overview() {
        Map<OutboxStatus, Long> counts;
        List<OutboxMessage> dead;
        try {
            counts = outboxStore.countByStatus();
            dead = outboxStore.findDead(safeLimit(properties.getAdmin().getDeadLetterLimit()));
        } catch (UnsupportedOperationException e) {
            log.debug("当前 OutboxStore 不支持死信管理：{}", e.getMessage());
            return Overview.unsupported();
        }
        OutboxPatrolMetrics patrol = patrolMetrics.getIfAvailable();
        OutboxArchiveMetrics archive = archiveMetrics.getIfAvailable();
        return new Overview(true,
                counts.getOrDefault(OutboxStatus.PENDING, 0L),
                counts.getOrDefault(OutboxStatus.SENDING, 0L),
                counts.getOrDefault(OutboxStatus.SENT, 0L),
                counts.getOrDefault(OutboxStatus.FAILED, 0L),
                patrol == null ? null : patrol.snapshot(),
                archive == null ? null : archive.snapshot(),
                dead.stream().map(DeadLetter::of).toList());
    }

    /**
     * 重投：按逗号分隔的 {@code messageIds}，或按 {@code replayAllDead} 批量捞最近的死信。
     * <p>
     * 参数用 actuator 原生的查询/表单参数而不是 JSON body：写操作的参数绑定在 web 与 JMX 下走同一套规则，
     * body 反序列化只在 web 下成立，运维还得记两种调用方式。{@code messageIds} 用逗号分隔即可，
     * 消息 ID 里不允许出现逗号（业务侧生成时已按此约定）。
     */
    @WriteOperation
    public ReplayResult replay(@Nullable String messageIds, @Nullable Boolean replayAllDead, @Nullable Integer limit) {
        List<String> ids = normalize(messageIds);
        boolean replayAll = Boolean.TRUE.equals(replayAllDead);
        if (!ids.isEmpty() && replayAll) {
            throw new InvalidEndpointRequestException("messageIds 与 replayAllDead 只能二选一", "messageIds/replayAllDead");
        }
        if (ids.isEmpty() && !replayAll) {
            throw new InvalidEndpointRequestException("messageIds 与 replayAllDead 至少给一个", "messageIds/replayAllDead");
        }
        if (replayAll) {
            int safeLimit = safeLimit(limit == null ? properties.getAdmin().getReplayLimit() : limit);
            ids = outboxStore.findDead(safeLimit).stream().map(OutboxMessage::messageId).toList();
        }
        int replayed = outboxStore.replayDead(ids, Instant.now());
        log.info("死信重投：请求 {} 条，实际放回队列 {} 条，messageId={}{}", ids.size(), replayed,
                ids.stream().limit(LOG_ID_LIMIT).toList(),
                ids.size() > LOG_ID_LIMIT ? "（已截断）" : "");
        return new ReplayResult(ids.size(), replayed);
    }

    private static List<String> normalize(String messageIds) {
        if (messageIds == null || messageIds.isBlank()) {
            return List.of();
        }
        return Arrays.stream(messageIds.split(","))
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private static int safeLimit(int limit) {
        return Math.max(1, Math.min(limit, MAX_LIMIT));
    }

    /**
     * 概览响应。{@code supported=false} 表示当前存储实现没实现统计与重投；
     * {@code patrol}/{@code archive} 为 {@code null} 表示对应组件没装配。
     */
    public record Overview(boolean supported, long pending, long sending, long sent, long failed,
                           OutboxPatrolMetrics.Snapshot patrol, OutboxArchiveMetrics.Snapshot archive,
                           List<DeadLetter> deadLetters) {

        /**
         * 存储实现不支持时的占位响应。
         */
        public static Overview unsupported() {
            return new Overview(false, 0, 0, 0, 0, null, null, List.of());
        }
    }

    /**
     * 死信摘要，故意不带 payload：里面可能有手机号、金额，排查时用 messageId 去业务库查。
     */
    public record DeadLetter(Long id, String messageId, String topic, int retryCount, String lastError,
                             Instant updatedAt) {

        /**
         * 从库里的记录裁剪出摘要。
         */
        public static DeadLetter of(OutboxMessage message) {
            return new DeadLetter(message.id(), message.messageId(), message.topic(), message.retryCount(),
                    message.lastError(), message.updatedAt());
        }
    }

    /**
     * 重投结果：{@code replayed < requested} 说明命中的记录已不是 FAILED，不算失败。
     */
    public record ReplayResult(int requested, int replayed) {
    }
}
