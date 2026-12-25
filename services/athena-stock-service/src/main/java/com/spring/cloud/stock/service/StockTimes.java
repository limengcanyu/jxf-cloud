package com.spring.cloud.stock.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 库存侧唯一的时间口径：库里的 {@code DATETIME} 一律存<b>业务时区墙钟</b>，不随 JVM 时区变化。
 *
 * <p>为什么要有这个类：{@code DATETIME} 无时区，存什么字面量就显示什么。写入口径固定成
 * 北京时间之后，归档 cutoff 却用 {@code Timestamp.from(Instant)} 绑参数——Connector/J 会按
 * <b>JVM 默认时区</b>再折算一次，同一份代码在 UTC 的 CI 上窗口比本机宽 8 小时，部署到 UTC+9
 * 又比配置窄 1 小时（见 {@code docs/design/stock-time-zone.md} 的实测表）。</p>
 *
 * <p>所以这里只暴露 {@link LocalDateTime}：{@code Instant} / {@code Timestamp} 不进任何 SQL
 * 参数，JVM 时区就再也影响不到落库值。</p>
 */
public final class StockTimes {

    /** 业务时区。硬编码是刻意的：可配的话同一个库会被两种时区写过，而且事后分辨不出来。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private StockTimes() {
    }

    /** 当前时刻的业务时区墙钟，直接写库。 */
    public static LocalDateTime now() {
        return LocalDateTime.now(ZONE);
    }

    /** 把瞬时刻换成业务时区墙钟，归档 cutoff 与任何要进 {@code DATETIME} 的比较都走这里。 */
    public static LocalDateTime toLocal(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZONE);
    }
}
