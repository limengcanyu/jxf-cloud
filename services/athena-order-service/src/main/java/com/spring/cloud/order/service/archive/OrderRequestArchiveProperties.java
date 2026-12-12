package com.spring.cloud.order.service.archive;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 下单幂等表归档配置，前缀 {@code athena.order.request-archive}。
 */
@Data
@ConfigurationProperties(prefix = "athena.order.request-archive")
public class OrderRequestArchiveProperties {

    /**
     * 是否启用归档。默认关闭：它会删幂等键，删早了会让迟到的重发再下一单。
     */
    private boolean enabled = false;

    /**
     * 保留窗口：比这更早的已受理记录会被删掉。删掉的键等于不再去重，
     * 必须长于一次下单最晚可能被重发的间隔。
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
