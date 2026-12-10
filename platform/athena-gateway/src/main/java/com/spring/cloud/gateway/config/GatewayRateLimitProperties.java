package com.spring.cloud.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 网关层限流配置，前缀 {@code athena.gateway.ratelimit}。
 */
@ConfigurationProperties(prefix = "athena.gateway.ratelimit")
public class GatewayRateLimitProperties {

    /**
     * 是否启用网关层限流。
     */
    private boolean enabled = true;

    /**
     * 每秒补充的令牌数，等于单实例允许的稳态 QPS。
     */
    private int replenishRate = 100;

    /**
     * 突发容量，允许短时间内打满这么多请求。
     */
    private long burstCapacity = 200;

    /**
     * 单次请求消耗的令牌数。
     */
    private int requestedTokens = 1;

    /**
     * Redis 键前缀。
     */
    private String keyPrefix = "athena:gateway:ratelimit:";

    /**
     * 不参与限流的路径，默认放过健康检查。
     */
    private List<String> excludePaths = new ArrayList<>(List.of("/actuator/**"));

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getReplenishRate() {
        return replenishRate;
    }

    public void setReplenishRate(int replenishRate) {
        this.replenishRate = replenishRate;
    }

    public long getBurstCapacity() {
        return burstCapacity;
    }

    public void setBurstCapacity(long burstCapacity) {
        this.burstCapacity = burstCapacity;
    }

    public int getRequestedTokens() {
        return requestedTokens;
    }

    public void setRequestedTokens(int requestedTokens) {
        this.requestedTokens = requestedTokens;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public List<String> getExcludePaths() {
        return excludePaths;
    }

    public void setExcludePaths(List<String> excludePaths) {
        this.excludePaths = excludePaths;
    }
}
