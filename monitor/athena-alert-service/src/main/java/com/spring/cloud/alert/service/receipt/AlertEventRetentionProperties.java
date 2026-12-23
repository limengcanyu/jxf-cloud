package com.spring.cloud.alert.service.receipt;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 告警事件的留存：只删「已恢复且够老」的行，{@code FIRING} 一行都不动。
 *
 * <p>窗口比死信（30 天）长得多：事件表是用来复盘、交接、追责的，半年足够，
 * 再长就只是让 {@code countPending()} 每次抓取多扫几万行。</p>
 */
@Data
@ConfigurationProperties(prefix = "athena.alert.retention")
public class AlertEventRetentionProperties {

    /**
     * 是否清理。关掉就只留不删，表由触发量决定大小。
     */
    private boolean enabled = true;

    /**
     * 保留天数，按 {@code received_at} 算，下限 30。
     */
    private int days = 180;

    /**
     * 清理周期。这件事不急，一天一次足够，不必和重投（15s）、死信清理（1h）挤在一起。
     */
    private Duration interval = Duration.ofHours(24);

    /**
     * 每批删多少。
     */
    private int batchSize = 500;

    /**
     * 一轮最多删几批（500 * 20 = 1 万行），删不完下一轮接着删。
     */
    private int maxBatches = 20;
}
