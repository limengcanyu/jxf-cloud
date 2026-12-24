package com.spring.cloud.stock.service.archive;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 调整凭据归档配置，前缀 {@code athena.stock.adjust-archive}。
 */
@Data
@ConfigurationProperties(prefix = "athena.stock.adjust-archive")
public class StockAdjustArchiveProperties {

    /**
     * 是否启用归档。默认关闭：它会删数据，必须显式打开。
     */
    private boolean enabled = false;

    /**
     * 保留窗口：比这更早的凭据会被删掉。
     *
     * <p>默认 365 天，比账本归档的 180 天长：账本里旧的 {@code ADJUST} 行被删之后，
     * 凭据是唯一还能说明「那天为什么动过数」的东西（见
     * {@code docs/design/stock-adjust-archive.md} 第 4 节）。</p>
     */
    private Duration retention = Duration.ofDays(365);

    /**
     * 跑批间隔。这张表日增量是「几次盘点」，一天一轮足够。
     */
    private Duration interval = Duration.ofHours(24);

    /**
     * 单批删除行数，对应 {@code DELETE ... LIMIT}。
     */
    private int batchSize = 1000;

    /**
     * 单轮最多跑几批，积压再多也分摊到多轮。
     */
    private int maxBatches = 20;

    /**
     * 管理端点（{@code /actuator/stock-adjust-archive}）配置。
     */
    private Admin admin = new Admin();

    /**
     * 管理端点开关。端点会给归档加一个「手动跑一轮」的入口，默认不装配；
     * 打开后还要把 {@code stock-adjust-archive} 加进 {@code management.endpoints.web.exposure.include}。
     */
    @Data
    public static class Admin {

        /**
         * 是否装配 {@code /actuator/stock-adjust-archive}。
         */
        private boolean enabled = false;
    }
}
