package com.spring.cloud.common.message.kafka.lag;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 消费 lag 采集配置，前缀 {@code athena.reliable-message.kafka.lag}。
 *
 * <p>默认关闭：本地开发不启 Kafka 也能起服务，k8s 里按需打开。</p>
 */
@ConfigurationProperties(prefix = "athena.reliable-message.kafka.lag")
public class ConsumerLagProperties {

    /**
     * 是否开启 lag 采集。
     */
    private boolean enabled;

    /**
     * 采集间隔，必须明显大于 AdminClient 的 {@code default.api.timeout.ms}（10 秒）。
     */
    private Duration interval = Duration.ofSeconds(30);

    /**
     * 要观测的消费组；为空时取 {@code spring.kafka.consumer.group-id}。
     */
    private List<String> groupIds = new ArrayList<>();

    /**
     * 只观测这些前缀的 topic；为空表示不限。
     */
    private List<String> topicPrefixes = new ArrayList<>();

    /**
     * broker 地址；为空时取 {@code spring.kafka.bootstrap-servers}。
     */
    private String bootstrapServers;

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

    public List<String> getGroupIds() {
        return groupIds;
    }

    public void setGroupIds(List<String> groupIds) {
        this.groupIds = groupIds;
    }

    public List<String> getTopicPrefixes() {
        return topicPrefixes;
    }

    public void setTopicPrefixes(List<String> topicPrefixes) {
        this.topicPrefixes = topicPrefixes;
    }

    public String getBootstrapServers() {
        return bootstrapServers;
    }

    public void setBootstrapServers(String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }
}
