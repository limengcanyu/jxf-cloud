package com.spring.cloud.stock.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 时间口径的三条底线：业务时区不许被改、换算不许算错、{@code now()} 必须跟着业务时区走。
 *
 * <p>这三条在本地（UTC+8）都容易绿，所以第 2 条的正确用法是配合 {@code -Duser.timezone=UTC}
 * 的回归一起看：把 {@code now()} 写成 {@code LocalDateTime.now()} 时，只有 UTC 下才会红。</p>
 */
class StockTimesTest {

    @Test
    @DisplayName("固定瞬时刻换算：02:42Z 就是上海 10:42，与 JVM 时区无关")
    void toLocalPinsShanghai() {
        assertEquals(LocalDateTime.of(2026, 12, 25, 10, 42),
                StockTimes.toLocal(Instant.parse("2026-12-25T02:42:00Z")));
    }

    @Test
    @DisplayName("now() 写的是业务时区墙钟，不是 JVM 墙钟")
    void nowFollowsBusinessZone() {
        LocalDateTime businessNow = StockTimes.toLocal(Instant.now());
        Duration gap = Duration.between(StockTimes.now(), businessNow).abs();
        assertTrue(gap.compareTo(Duration.ofSeconds(2)) < 0,
                "now() 与「此刻换算到业务时区」必须只差执行间隔，实际差 " + gap
                        + "（UTC 下会差 8 小时）");
    }

    @Test
    @DisplayName("业务时区常量就是 Asia/Shanghai，不许为了迁就 CI 改成 systemDefault")
    void zoneIsShanghai() {
        assertEquals(ZoneId.of("Asia/Shanghai"), StockTimes.ZONE);
    }
}
