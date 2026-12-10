package com.spring.cloud.point.service.reconcile;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 对账配置，前缀 {@code athena.point.reconcile}。
 */
@Data
@ConfigurationProperties(prefix = "athena.point.reconcile")
public class PointReconcileProperties {

    /**
     * 是否启用对账。默认关闭：它是全表扫描，不该在每个开发环境里跑。
     */
    private boolean enabled = false;

    /**
     * 扫描间隔。
     */
    private Duration interval = Duration.ofHours(24);

    /**
     * 单次查询最多返回多少条不一致，防止一次日志刷屏；超出的部分下一轮还能查出来。
     */
    private int maxMismatch = 20;
}
