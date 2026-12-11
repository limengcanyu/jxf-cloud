package com.spring.cloud.stock.service.archive;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 幂等表归档配置，前缀 {@code athena.stock.deduct-archive}。
 */
@Data
@ConfigurationProperties(prefix = "athena.stock.deduct-archive")
public class StockDeductArchiveProperties {

    /**
     * 是否启用归档。默认关闭：它会删数据，必须显式打开。
     */
    private boolean enabled = false;

    /**
     * 保留窗口：比这更早的幂等记录会被删掉。删掉的键等于不再去重，
     * 必须长于同一笔扣减最晚可能被重放的间隔。
     */
    private Duration retention = Duration.ofDays(30);

    /**
     * 跑批间隔。
     */
    private Duration interval = Duration.ofHours(1);

    /**
     * 单批删除行数，对应 {@code DELETE ... LIMIT}。
     */
    private int batchSize = 1000;

    /**
     * 单轮最多跑几批，积压再多也分摊到多轮。
     */
    private int maxBatches = 20;
}
