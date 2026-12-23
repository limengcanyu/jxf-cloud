package com.spring.cloud.alert.service.receipt;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 告警出站通知配置，前缀 {@code athena.alert.notify}。
 *
 * <p>第一版只有 webhook 一条通道：一个 URL、一个 JSON 体、一个可选签名头。</p>
 */
@Data
@ConfigurationProperties(prefix = "athena.alert.notify")
public class AlertNotifyProperties {

    private Webhook webhook = new Webhook();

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
    }
}
