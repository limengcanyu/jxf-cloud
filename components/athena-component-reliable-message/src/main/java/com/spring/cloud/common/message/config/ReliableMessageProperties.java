package com.spring.cloud.common.message.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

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
     * 实例标识，默认取主机名 + 随机串，记录在 owner 字段便于定位。
     */
    private String instanceId;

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

    public String getInstanceId() {
        return instanceId;
    }

    public void setInstanceId(String instanceId) {
        this.instanceId = instanceId;
    }
}
