package com.spring.cloud.point.service.expiry;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 过期任务配置，前缀 {@code athena.point.expiry}。积分的有效期在 {@code athena.point.lot.ttl}。
 */
@Data
@ConfigurationProperties(prefix = "athena.point.expiry")
public class PointExpireProperties {

    /**
     * 是否启用过期任务。默认关闭：它会改余额，必须显式打开。
     */
    private boolean enabled = false;

    /**
     * 扫描间隔。
     */
    private Duration interval = Duration.ofHours(1);

    /**
     * 单轮最多处理多少批，防止一次把积压的到期批次全跑完、长时间占住连接。
     */
    private int batchSize = 200;

    /**
     * 管理端点（{@code /actuator/point-expiry}）配置。
     */
    private Admin admin = new Admin();

    /**
     * 管理端点开关。端点会给任务加一个「手动跑一轮」的入口，默认不装配；
     * 打开后还要把 {@code point-expiry} 加进 {@code management.endpoints.web.exposure.include}。
     */
    @Data
    public static class Admin {

        /**
         * 是否装配 {@code /actuator/point-expiry}。
         */
        private boolean enabled = false;
    }
}
