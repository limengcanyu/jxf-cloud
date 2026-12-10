package com.spring.cloud.point.service.credit;

import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PointRewardRuleTest {

    private final PointRewardRule rule = new PointRewardRule();

    @Test
    @DisplayName("每 1 元 1 分")
    void onePointPerYuan() {
        assertEquals(5, rule.reward(new BigDecimal("5.00")));
        assertEquals(100, rule.reward(new BigDecimal("100")));
    }

    @Test
    @DisplayName("小数向下取整，不多给")
    void floorsCents() {
        assertEquals(9, rule.reward(new BigDecimal("9.99")));
        assertEquals(0, rule.reward(new BigDecimal("0.99")));
    }

    @Test
    @DisplayName("0 元、负数、null 都不产生积分")
    void noPointsForNonPositive() {
        assertEquals(0, rule.reward(BigDecimal.ZERO));
        assertEquals(0, rule.reward(new BigDecimal("-5.00")));
        assertEquals(0, rule.reward(null));
    }
}
