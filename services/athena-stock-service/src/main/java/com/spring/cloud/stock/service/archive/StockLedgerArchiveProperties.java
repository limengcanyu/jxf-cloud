package com.spring.cloud.stock.service.archive;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 账本归档配置，前缀 {@code athena.stock.ledger-archive}。
 */
@Data
@ConfigurationProperties(prefix = "athena.stock.ledger-archive")
public class StockLedgerArchiveProperties {

    /**
     * 是否启用归档。默认关闭：它会删数据，必须显式打开。
     */
    private boolean enabled = false;

    /**
     * 保留窗口：比这更早的账本行会被删掉。账本是审计材料，比幂等表的 30 天要久。
     *
     * <p>窗口外的行也不是全删——每个商品恒留最后一行，见 {@link StockLedgerArchiver}。</p>
     */
    private Duration retention = Duration.ofDays(180);

    /**
     * 跑批间隔。账本的增长速度是「每天扣减次数」，一天四轮足够。
     */
    private Duration interval = Duration.ofHours(6);

    /**
     * 单批删除行数，对应 {@code DELETE ... LIMIT}。
     */
    private int batchSize = 1000;

    /**
     * 单轮最多跑几批，积压再多也分摊到多轮。
     */
    private int maxBatches = 20;

    /**
     * 管理端点（{@code /actuator/stock-ledger-archive}）配置。
     */
    private Admin admin = new Admin();

    /**
     * 管理端点开关。端点会给归档加一个「手动跑一轮」的入口，默认不装配；
     * 打开后还要把 {@code stock-ledger-archive} 加进 {@code management.endpoints.web.exposure.include}。
     */
    @Data
    public static class Admin {

        /**
         * 是否装配 {@code /actuator/stock-ledger-archive}。
         */
        private boolean enabled = false;
    }
}
