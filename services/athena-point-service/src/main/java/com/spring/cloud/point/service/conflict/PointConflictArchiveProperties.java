package com.spring.cloud.point.service.conflict;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 冲突明细归档配置，前缀 {@code athena.point.conflict-archive}。
 */
@Data
@ConfigurationProperties(prefix = "athena.point.conflict-archive")
public class PointConflictArchiveProperties {

    /**
     * 是否启用归档。默认关闭：它会删数据，必须显式打开。
     */
    private boolean enabled = false;

    /**
     * 保留窗口：比这更早的冲突明细会被删掉。
     *
     * <p>冲突是事后追溯的证据，不是幂等键，所以窗口比 {@code point_flow}（30 天）更长。</p>
     */
    private Duration retention = Duration.ofDays(90);

    /**
     * 跑批间隔。
     */
    private Duration interval = Duration.ofHours(1);

    /**
     * 单批删除行数，对应 {@code DELETE ... LIMIT}。
     */
    private int batchSize = 500;

    /**
     * 单轮最多跑几批，积压再多也分摊到多轮。
     */
    private int maxBatches = 20;

    /**
     * 管理端点（{@code /actuator/point-conflict-archive}）配置。
     */
    private Admin admin = new Admin();

    /**
     * 管理端点开关。默认不装配；打开后还要把 {@code point-conflict-archive}
     * 加进 {@code management.endpoints.web.exposure.include}。
     */
    @Data
    public static class Admin {

        /**
         * 是否装配 {@code /actuator/point-conflict-archive}。
         */
        private boolean enabled = false;
    }
}
