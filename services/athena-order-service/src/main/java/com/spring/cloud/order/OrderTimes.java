package com.spring.cloud.order;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 订单侧唯一的时间口径：库里的 {@code DATETIME} 一律存<b>业务时区墙钟</b>，不随 JVM 时区变化。
 *
 * <p>为什么要有这个类：{@code order_request.created_at} 一直由 {@code OrderServiceImpl} 用
 * {@code LocalDateTime.now(Asia/Shanghai)} 写入（北京墙钟），而归档 cutoff 却用
 * {@code Timestamp.from(Instant)} 绑参数——Connector/J 会按<b>JVM 默认时区</b>再折算一次。
 * JVM 时区是 UTC 时 cutoff 比行数据早 8 小时，30 天窗口实际变成 30 天 8 小时，
 * 窗口外的行多留 8 小时（见 {@code docs/design/time-zone-audit.md} 的 D1）。</p>
 *
 * <p>所以这里只暴露 {@link LocalDateTime}：{@code Instant} / {@code Timestamp} 不进任何 SQL
 * 参数，JVM 时区就再也影响不到落库值。与库存侧的 {@code StockTimes} 是同一个约定，
 * 但两边各自持有——两个服务的部署时区可以不同，共用一个静态类会让「改一处影响两个服务」
 * 变成默认行为。</p>
 */
public final class OrderTimes {

    /** 业务时区。硬编码是刻意的：可配的话同一个库会被两种时区写过，而且事后分辨不出来。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private OrderTimes() {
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
