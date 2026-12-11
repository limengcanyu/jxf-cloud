package com.spring.cloud.point.service.lot;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 积分批次配置，前缀 {@code athena.point.lot}。
 */
@Data
@ConfigurationProperties(prefix = "athena.point.lot")
public class PointLotProperties {

    /**
     * 新入账积分的有效期，从入账时间起算；{@code <= 0} 表示永不过期。
     *
     * <p>按「入账时间 + ttl」而不是自然年年底：后者会让 12 月 31 日入账的积分第二天就过期。
     */
    private Duration ttl = Duration.ofDays(365);
}
