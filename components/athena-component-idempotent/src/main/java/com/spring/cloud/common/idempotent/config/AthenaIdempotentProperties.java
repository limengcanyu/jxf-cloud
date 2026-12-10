package com.spring.cloud.common.idempotent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 幂等组件配置，前缀 {@code athena.idempotent}。
 */
@ConfigurationProperties(prefix = "athena.idempotent")
public class AthenaIdempotentProperties {

    /**
     * 是否启用幂等拦截，关闭后注解退化为无副作用的标记。
     */
    private boolean enabled = true;

    /**
     * Redis 键前缀，多环境共用一个库时用来隔离。
     */
    private String keyPrefix = "athena:idem";

    /**
     * 默认去重窗口。
     */
    private Duration defaultTtl = Duration.ofSeconds(10);

    /**
     * 令牌签发后的有效期。
     */
    private Duration tokenTtl = Duration.ofMinutes(10);

    /**
     * Redis 不可用时是否放行；默认 false，宁可报错也不重复扣款。
     */
    private boolean failOpen = false;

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

    public Duration getDefaultTtl() {
        return defaultTtl;
    }

    public void setDefaultTtl(Duration defaultTtl) {
        this.defaultTtl = defaultTtl;
    }

    public Duration getTokenTtl() {
        return tokenTtl;
    }

    public void setTokenTtl(Duration tokenTtl) {
        this.tokenTtl = tokenTtl;
    }

    public boolean isFailOpen() {
        return failOpen;
    }

    public void setFailOpen(boolean failOpen) {
        this.failOpen = failOpen;
    }
}
