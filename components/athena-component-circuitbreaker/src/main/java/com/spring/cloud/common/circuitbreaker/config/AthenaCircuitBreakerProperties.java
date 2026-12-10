package com.spring.cloud.common.circuitbreaker.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 熔断默认策略，前缀 {@code athena.circuitbreaker}。
 * <p>
 * 只影响未单独配置的客户端（configureDefault），业务按客户端覆盖时以业务为准。
 */
@ConfigurationProperties(prefix = "athena.circuitbreaker")
public class AthenaCircuitBreakerProperties {

    /**
     * 是否启用默认熔断策略装配。
     */
    private boolean enabled = true;

    /**
     * 失败率阈值，超过即打开熔断。
     */
    private float failureRateThreshold = 50F;

    /**
     * 慢调用判定时长。
     */
    private Duration slowCallDuration = Duration.ofSeconds(2);

    /**
     * 慢调用比例阈值。
     */
    private float slowCallRateThreshold = 80F;

    /**
     * 滑动窗口大小（按调用次数统计）。
     */
    private int slidingWindowSize = 20;

    /**
     * 窗口内最少调用次数，样本不足不统计，避免启动期误熔断。
     */
    private int minimumNumberOfCalls = 10;

    /**
     * 熔断打开后的等待时长，到期进入半开。
     */
    private Duration waitDurationInOpenState = Duration.ofSeconds(10);

    /**
     * 半开状态允许的试探调用数。
     */
    private int permittedNumberOfCallsInHalfOpenState = 3;

    /**
     * 调用超时，超过即降级。
     */
    private Duration timeout = Duration.ofSeconds(3);

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public float getFailureRateThreshold() {
        return failureRateThreshold;
    }

    public void setFailureRateThreshold(float failureRateThreshold) {
        this.failureRateThreshold = failureRateThreshold;
    }

    public Duration getSlowCallDuration() {
        return slowCallDuration;
    }

    public void setSlowCallDuration(Duration slowCallDuration) {
        this.slowCallDuration = slowCallDuration;
    }

    public float getSlowCallRateThreshold() {
        return slowCallRateThreshold;
    }

    public void setSlowCallRateThreshold(float slowCallRateThreshold) {
        this.slowCallRateThreshold = slowCallRateThreshold;
    }

    public int getSlidingWindowSize() {
        return slidingWindowSize;
    }

    public void setSlidingWindowSize(int slidingWindowSize) {
        this.slidingWindowSize = slidingWindowSize;
    }

    public int getMinimumNumberOfCalls() {
        return minimumNumberOfCalls;
    }

    public void setMinimumNumberOfCalls(int minimumNumberOfCalls) {
        this.minimumNumberOfCalls = minimumNumberOfCalls;
    }

    public Duration getWaitDurationInOpenState() {
        return waitDurationInOpenState;
    }

    public void setWaitDurationInOpenState(Duration waitDurationInOpenState) {
        this.waitDurationInOpenState = waitDurationInOpenState;
    }

    public int getPermittedNumberOfCallsInHalfOpenState() {
        return permittedNumberOfCallsInHalfOpenState;
    }

    public void setPermittedNumberOfCallsInHalfOpenState(int permittedNumberOfCallsInHalfOpenState) {
        this.permittedNumberOfCallsInHalfOpenState = permittedNumberOfCallsInHalfOpenState;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }
}
