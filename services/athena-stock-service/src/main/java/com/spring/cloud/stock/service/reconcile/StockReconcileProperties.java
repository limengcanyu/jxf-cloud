package com.spring.cloud.stock.service.reconcile;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 库存对账配置，前缀 {@code athena.stock.reconcile}。
 */
@Data
@ConfigurationProperties(prefix = "athena.stock.reconcile")
public class StockReconcileProperties {

    /**
     * 是否启用定时对账。默认关闭：对账是全表扫描，不该在每个开发环境里跑。
     *
     * <p>关掉只影响定时器，{@code GET /stock/reconciler} 仍然随时能手工跑一次。</p>
     */
    private boolean enabled = false;

    /**
     * 扫描间隔。
     */
    private Duration interval = Duration.ofHours(24);

    /**
     * 每条检查最多返回多少条，防止一次日志刷屏；超出的部分下一轮还能查出来。
     */
    private int maxMismatch = 20;
}
