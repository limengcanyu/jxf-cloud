package com.spring.cloud.alert.service.receipt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 退避曲线：10s → 20s → 40s → 80s，超过上限就封顶。
 */
class AlertNotifyRetryBackoffTest {

    @Test
    @DisplayName("默认配置：10s、20s、40s、80s、160s")
    void doublesEachAttempt() {
        AlertNotifyProperties.Retry config = retryConfig();

        assertEquals(Duration.ofSeconds(10), AlertNotifyRetryBackoff.delay(config, 1));
        assertEquals(Duration.ofSeconds(20), AlertNotifyRetryBackoff.delay(config, 2));
        assertEquals(Duration.ofSeconds(40), AlertNotifyRetryBackoff.delay(config, 3));
        assertEquals(Duration.ofSeconds(80), AlertNotifyRetryBackoff.delay(config, 4));
        assertEquals(Duration.ofSeconds(160), AlertNotifyRetryBackoff.delay(config, 5));
    }

    @Test
    @DisplayName("超过 max-delay 就封顶，不会越等越久")
    void capsAtMaxDelay() {
        AlertNotifyProperties.Retry config = retryConfig();

        assertEquals(Duration.ofMinutes(5), AlertNotifyRetryBackoff.delay(config, 6));
        assertEquals(Duration.ofMinutes(5), AlertNotifyRetryBackoff.delay(config, 200));
    }

    @Test
    @DisplayName("attempts 小于 1 时按第一次算")
    void treatsNonPositiveAsFirst() {
        AlertNotifyProperties.Retry config = retryConfig();

        assertEquals(Duration.ofSeconds(10), AlertNotifyRetryBackoff.delay(config, 0));
        assertEquals(Duration.ofSeconds(10), AlertNotifyRetryBackoff.delay(config, -3));
    }

    static AlertNotifyProperties.Retry retryConfig() {
        AlertNotifyProperties.Retry config = new AlertNotifyProperties.Retry();
        config.setMaxAttempts(5);
        config.setInitialDelay(Duration.ofSeconds(10));
        config.setMultiplier(2);
        config.setMaxDelay(Duration.ofMinutes(5));
        return config;
    }
}
