package com.spring.cloud.alert.service.receipt;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 告警出站通知配置，前缀 {@code athena.alert.notify}。
 *
 * <p>两条通道相关配置：{@code webhook} 管怎么发，{@code retry} 管发失败了怎么办。</p>
 */
@Data
@ConfigurationProperties(prefix = "athena.alert.notify")
public class AlertNotifyProperties {

    private Webhook webhook = new Webhook();

    private Retry retry = new Retry();

    /**
     * HTTP webhook 通道。
     */
    @Data
    public static class Webhook {

        /**
         * 是否启用。默认关闭：出站是往外发请求，必须显式打开。
         */
        private boolean enabled = false;

        /**
         * 接收地址（钉钉 / 飞书 / 企业微信 / Slack 的机器人入站口都能用，中间自己转一层）。
         * {@code enabled=true} 时必填，且必须是 http(s)，否则启动即失败。
         */
        private String url;

        /**
         * 单次请求超时，含连接与读取。必须为正。
         */
        private Duration timeout = Duration.ofSeconds(3);

        /**
         * HMAC-SHA256 密钥。配了就在头上带 {@code X-Athena-Signature: sha256=<hex>}，空白当没配。
         */
        private String secret;

        /**
         * 推群的最小严重度：{@code none}（默认，全推）/ {@code warning} / {@code critical}。
         *
         * <p>只影响推群，不影响落库；{@code resolved} 与「severity 缺失」永远推——
         * 恢复不通知会让人以为还在响，不知道多严重就当严重处理。写错启动即失败。</p>
         */
        private String minSeverity = "none";
    }

    /**
     * 首发失败之后的重投。关掉就退回「失败只记账」，不再入队。
     *
     * <p>默认打开：只要 webhook 开着，丢了通知就是事故，不该还要再记得开一个开关。</p>
     */
    @Data
    public static class Retry {

        /**
         * 是否重投。{@code webhook.enabled=false} 时它没有意义（那种情况记 skipped，不入队）。
         */
        private boolean enabled = true;

        /**
         * 最多失败几次就转死信（含首发失败那一次）。必须 &gt;= 1。
         */
        private int maxAttempts = 5;

        /**
         * 第一次失败后等多久再试。
         */
        private Duration initialDelay = Duration.ofSeconds(10);

        /**
         * 退避倍数，必须 &gt; 1。
         */
        private double multiplier = 2;

        /**
         * 单次等待的上限，封顶后不再变长。必须 &gt;= initialDelay。
         */
        private Duration maxDelay = Duration.ofMinutes(5);

        /**
         * 扫描周期。
         */
        private Duration interval = Duration.ofSeconds(15);

        /**
         * 单轮最多发几条。
         */
        private int batchSize = 20;

        /**
         * 抢占租约：抢占时把 next_attempt_at 推到「现在 + 本值」，避免两个实例发同一条。
         * 必须大于 {@code webhook.timeout}，否则还没发完租约就过期了。
         */
        private Duration claimLease = Duration.ofSeconds(60);

        private Archive archive = new Archive();
    }

    /**
     * 死信清理：{@code DEAD} 行留多久。
     *
     * <p>{@code PENDING} 永不清理——它还没发出去，删掉等于把这条通知彻底丢了。</p>
     */
    @Data
    public static class Archive {

        /**
         * 是否清理。关掉就只留不删，量由失败量决定。
         */
        private boolean enabled = true;

        /**
         * 死信保留窗口，按 {@code updated_at} 算（replay 过又从新算），下限 7 天。
         */
        private Duration retention = Duration.ofDays(30);

        /**
         * 清理周期。与重投的 15 秒不在一个量级，所以是独立定时器。
         */
        private Duration interval = Duration.ofHours(1);

        /**
         * 每批删多少。
         */
        private int batchSize = 200;

        /**
         * 一轮最多删几批（200 * 10 = 2000 行），删不完下一轮接着删。
         */
        private int maxBatches = 10;
    }
}
