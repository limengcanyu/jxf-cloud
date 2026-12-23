package com.spring.cloud.alert.service.receipt;

import java.time.Duration;

/**
 * 退避计算：{@code initialDelay * multiplier^(attempts-1)}，超过 {@code maxDelay} 就封顶。
 *
 * <p>{@code attempts} 从 1 起（1 = 首发失败后第一次等待）。默认 10s → 20s → 40s → 80s → 160s，
 * 这个量级盖得住「对端滚动重启」这种最常见的失败，又不至于让一条过时告警在半小时后冒出来。</p>
 */
final class AlertNotifyRetryBackoff {

    private AlertNotifyRetryBackoff() {
    }

    /**
     * 第 {@code attempts} 次失败之后要等多久。
     *
     * <p>先比较再乘：{@code attempts} 很大时 {@code Math.pow} 会算出 {@code Infinity}，
     * 转 {@code long} 会变成 {@code Long.MAX_VALUE} 甚至负数，所以用 {@code double} 比较、只在安全区间里取整。</p>
     */
    static Duration delay(AlertNotifyProperties.Retry config, int attempts) {
        long initialMillis = config.getInitialDelay().toMillis();
        long maxMillis = config.getMaxDelay().toMillis();
        double rawMillis = initialMillis * Math.pow(config.getMultiplier(), Math.max(attempts, 1) - 1);
        if (rawMillis >= maxMillis) {
            return config.getMaxDelay();
        }
        return Duration.ofMillis((long) rawMillis);
    }
}
