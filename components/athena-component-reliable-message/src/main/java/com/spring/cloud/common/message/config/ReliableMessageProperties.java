package com.spring.cloud.common.message.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可靠消息配置，前缀 {@code athena.reliable-message}。
 */
@ConfigurationProperties(prefix = "athena.reliable-message")
public class ReliableMessageProperties {

    /**
     * 是否启用可靠消息装配。
     */
    private boolean enabled = true;

    /**
     * 本地消息表名。
     */
    private String outboxTable = "athena_outbox_message";

    /**
     * 消费去重表名。
     */
    private String consumedTable = "athena_consumed_message";

    /**
     * 单轮最多投递条数。
     */
    private int batchSize = 50;

    /**
     * 最大投递次数，超过转死信。
     */
    private int maxRetry = 5;

    /**
     * 首次重试间隔。
     */
    private Duration initialBackoff = Duration.ofSeconds(5);

    /**
     * 退避上限。
     */
    private Duration maxBackoff = Duration.ofMinutes(5);

    /**
     * 扫描间隔。
     */
    private Duration dispatchInterval = Duration.ofSeconds(5);

    /**
     * SENDING 状态的僵死回收阈值。
     */
    private Duration lockTimeout = Duration.ofSeconds(60);

    /**
     * 是否启用投递定时器。只消费不发消息的服务置 false，避免每轮空扫 outbox 表。
     */
    private boolean dispatchEnabled = true;

    /**
     * 实例标识，默认取主机名 + 随机串，记录在 owner 字段便于定位。
     */
    private String instanceId;

    /**
     * 死信重投管理端点配置。
     */
    private Admin admin = new Admin();

    /**
     * 消费去重表归档配置，默认关闭：删数据是运维动作。
     */
    private Archive archive = new Archive();

    /**
     * 补偿巡检配置，默认开启：只读，能发现「指标全绿但消息不动」的盲区。
     */
    private Patrol patrol = new Patrol();

    /**
     * outbox 表归档配置，默认关闭：删数据是运维动作。
     */
    private OutboxArchive outboxArchive = new OutboxArchive();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getOutboxTable() {
        return outboxTable;
    }

    public void setOutboxTable(String outboxTable) {
        this.outboxTable = outboxTable;
    }

    public String getConsumedTable() {
        return consumedTable;
    }

    public void setConsumedTable(String consumedTable) {
        this.consumedTable = consumedTable;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public int getMaxRetry() {
        return maxRetry;
    }

    public void setMaxRetry(int maxRetry) {
        this.maxRetry = maxRetry;
    }

    public Duration getInitialBackoff() {
        return initialBackoff;
    }

    public void setInitialBackoff(Duration initialBackoff) {
        this.initialBackoff = initialBackoff;
    }

    public Duration getMaxBackoff() {
        return maxBackoff;
    }

    public void setMaxBackoff(Duration maxBackoff) {
        this.maxBackoff = maxBackoff;
    }

    public Duration getDispatchInterval() {
        return dispatchInterval;
    }

    public void setDispatchInterval(Duration dispatchInterval) {
        this.dispatchInterval = dispatchInterval;
    }

    public Duration getLockTimeout() {
        return lockTimeout;
    }

    public void setLockTimeout(Duration lockTimeout) {
        this.lockTimeout = lockTimeout;
    }

    public boolean isDispatchEnabled() {
        return dispatchEnabled;
    }

    public void setDispatchEnabled(boolean dispatchEnabled) {
        this.dispatchEnabled = dispatchEnabled;
    }

    public String getInstanceId() {
        return instanceId;
    }

    public void setInstanceId(String instanceId) {
        this.instanceId = instanceId;
    }

    public Patrol getPatrol() {
        return patrol;
    }

    public void setPatrol(Patrol patrol) {
        this.patrol = patrol;
    }

    public OutboxArchive getOutboxArchive() {
        return outboxArchive;
    }

    public void setOutboxArchive(OutboxArchive outboxArchive) {
        this.outboxArchive = outboxArchive;
    }

    public Archive getArchive() {
        return archive;
    }

    public void setArchive(Archive archive) {
        this.archive = archive;
    }

    public Admin getAdmin() {
        return admin;
    }

    public void setAdmin(Admin admin) {
        this.admin = admin;
    }

    /**
     * 管理端点默认关闭：重投是运维动作，装上组件不等于把入口打开。
     */
    public static class Admin {

        /**
         * 是否装配 {@code /actuator/outbox} 端点。
         */
        private boolean enabled = false;

        /**
         * 概览里返回的死信摘要条数，超过 200 按 200 处理。
         */
        private int deadLetterLimit = 20;

        /**
         * 一次 {@code replayAllDead} 最多放回队列的条数。
         */
        private int replayLimit = 50;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getDeadLetterLimit() {
            return deadLetterLimit;
        }

        public void setDeadLetterLimit(int deadLetterLimit) {
            this.deadLetterLimit = deadLetterLimit;
        }

        public int getReplayLimit() {
            return replayLimit;
        }

        public void setReplayLimit(int replayLimit) {
            this.replayLimit = replayLimit;
        }
    }

    /**
     * outbox 补偿巡检：只读地发现「已经超期还没动」的消息。两条超期线必须分别大于
     * {@code max-backoff} 与 {@code lock-timeout}，否则正常退避/正常锁定会被误报。
     */
    public static class Patrol {

        /**
         * 是否启用巡检。
         */
        private boolean enabled = true;

        /**
         * 扫描间隔。
         */
        private Duration interval = Duration.ofMinutes(1);

        /**
         * PENDING 超期线，必须大于 max-backoff（默认 5 分钟）。
         */
        private Duration pendingStale = Duration.ofMinutes(10);

        /**
         * SENDING 超期线，必须大于 lock-timeout（默认 60 秒）。
         */
        private Duration sendingStale = Duration.ofMinutes(5);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getInterval() {
            return interval;
        }

        public void setInterval(Duration interval) {
            this.interval = interval;
        }

        public Duration getPendingStale() {
            return pendingStale;
        }

        public void setPendingStale(Duration pendingStale) {
            this.pendingStale = pendingStale;
        }

        public Duration getSendingStale() {
            return sendingStale;
        }

        public void setSendingStale(Duration sendingStale) {
            this.sendingStale = sendingStale;
        }
    }

    /**
     * 消费去重表归档：只保留近期窗口，删掉的键等于不再去重。
     */
    public static class Archive {

        /**
         * 是否启用归档。
         */
        private boolean enabled = false;

        /**
         * 保留窗口，必须长于消息可能被重投的最长间隔（含人工补投）。
         */
        private Duration retention = Duration.ofDays(7);

        /**
         * 扫描间隔。
         */
        private Duration interval = Duration.ofHours(1);

        /**
         * 单批删除行数。
         */
        private int batchLimit = 1000;

        /**
         * 单轮最多批数，限制一轮的删除总量。
         */
        private int maxBatches = 20;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getRetention() {
            return retention;
        }

        public void setRetention(Duration retention) {
            this.retention = retention;
        }

        public Duration getInterval() {
            return interval;
        }

        public void setInterval(Duration interval) {
            this.interval = interval;
        }

        public int getBatchLimit() {
            return batchLimit;
        }

        public void setBatchLimit(int batchLimit) {
            this.batchLimit = batchLimit;
        }

        public int getMaxBatches() {
            return maxBatches;
        }

        public void setMaxBatches(int maxBatches) {
            this.maxBatches = maxBatches;
        }
    }

    /**
     * outbox 表归档：只删已经投递成功的 {@code SENT} 行，PENDING/SENDING/FAILED 一律不碰。
     * <p>
     * 和消费去重表归档（{@link Archive}）的区别：那边删的是「不再去重」的键，这边删的是
     * 「已经投递完的凭证」，所以在投递不冲突的前提下保留窗口可以更长。
     */
    public static class OutboxArchive {

        /**
         * 是否启用归档。
         */
        private boolean enabled = false;

        /**
         * 默认保留窗口，从投递成功（updated_at）算起；只用于没有单独配置的 topic。
         */
        private Duration retention = Duration.ofDays(30);

        /**
         * 按 topic 覆盖保留窗口，可长可短。
         * <p>
         * 默认档删除时会排除这里列出的 topic——否则配了 90 天的 topic 也会在 30 天被清掉。
         */
        private Map<String, Duration> retentionByTopic = new LinkedHashMap<>();

        /**
         * 扫描间隔。
         */
        private Duration interval = Duration.ofHours(1);

        /**
         * 单批删除行数。
         */
        private int batchLimit = 1000;

        /**
         * 单轮最多批数，限制一轮的删除总量。
         */
        private int maxBatches = 20;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Duration getRetention() {
            return retention;
        }

        public void setRetention(Duration retention) {
            this.retention = retention;
        }

        public Map<String, Duration> getRetentionByTopic() {
            return retentionByTopic;
        }

        public void setRetentionByTopic(Map<String, Duration> retentionByTopic) {
            this.retentionByTopic = retentionByTopic;
        }

        public Duration getInterval() {
            return interval;
        }

        public void setInterval(Duration interval) {
            this.interval = interval;
        }

        public int getBatchLimit() {
            return batchLimit;
        }

        public void setBatchLimit(int batchLimit) {
            this.batchLimit = batchLimit;
        }

        public int getMaxBatches() {
            return maxBatches;
        }

        public void setMaxBatches(int maxBatches) {
            this.maxBatches = maxBatches;
        }
    }
}
