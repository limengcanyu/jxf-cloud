package com.spring.cloud.common.ratelimit.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 限流组件配置，前缀 {@code athena.ratelimit}。
 */
@ConfigurationProperties(prefix = "athena.ratelimit")
public class AthenaRateLimitProperties {

    /**
     * 是否启用限流拦截。
     */
    private boolean enabled = true;

    /**
     * Redis 键前缀。
     */
    private String keyPrefix = "athena:rate";

    /**
     * 默认每秒令牌数。
     */
    private int defaultPermits = 10;

    /**
     * 默认桶容量，0 表示等于每秒令牌数。
     */
    private int defaultBurst = 0;

    /**
     * Redis 不可用时是否放行；限流是保护措施，默认不让它拖垮业务。
     */
    private boolean failOpen = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public int getDefaultPermits() {
        return defaultPermits;
    }

    public void setDefaultPermits(int defaultPermits) {
        this.defaultPermits = defaultPermits;
    }

    public int getDefaultBurst() {
        return defaultBurst;
    }

    public void setDefaultBurst(int defaultBurst) {
        this.defaultBurst = defaultBurst;
    }

    public boolean isFailOpen() {
        return failOpen;
    }

    public void setFailOpen(boolean failOpen) {
        this.failOpen = failOpen;
    }
}
