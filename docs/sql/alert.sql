-- 告警回执：Alertmanager webhook 记账 + 值班确认。
-- 由 athena-alert-service 使用，建库语句见 docs/sql/README 或各环境初始化脚本。

CREATE TABLE IF NOT EXISTS `alert_event`
(
    `id`          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `fingerprint` VARCHAR(64)  NOT NULL COMMENT 'Alertmanager 告警指纹，同一告警跨轮次不变',
    `alert_name`  VARCHAR(128) NOT NULL COMMENT '告警名（labels.alertname）',
    `severity`    VARCHAR(32)  DEFAULT NULL COMMENT '级别（labels.severity）',
    `application` VARCHAR(128) DEFAULT NULL COMMENT '服务名（labels.application），没有则为空',
    `status`      VARCHAR(16)  NOT NULL COMMENT 'FIRING / RESOLVED',
    `summary`     VARCHAR(512) DEFAULT NULL COMMENT 'annotations.summary',
    `runbook_url` VARCHAR(512) DEFAULT NULL COMMENT 'annotations.runbook_url，处置手册链接',
    `group_key`   VARCHAR(255) DEFAULT NULL COMMENT 'Alertmanager groupKey，同一批通知共享',
    `starts_at`   DATETIME(3)  NOT NULL COMMENT '本轮开始时间（payload.alerts[].startsAt）',
    `ends_at`     DATETIME(3)  DEFAULT NULL COMMENT '恢复时间（RESOLVED 时才有）',
    `received_at` DATETIME(3)  NOT NULL COMMENT '本服务收到 webhook 的时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_fingerprint_starts` (`fingerprint`, `starts_at`),
    KEY `idx_received_at` (`received_at`),
    KEY `idx_alert_name` (`alert_name`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '告警事件：每次 webhook 每条 alert 一行';

CREATE TABLE IF NOT EXISTS `alert_ack`
(
    `fingerprint` VARCHAR(64)  NOT NULL COMMENT '告警指纹，一个告警只保留最近一次确认',
    `alert_name`  VARCHAR(128) NOT NULL COMMENT '冗余告警名，方便直接查',
    `ack_by`      VARCHAR(64)  NOT NULL COMMENT '谁确认的（用户名/工号）',
    `note`        VARCHAR(255) DEFAULT NULL COMMENT '处理说明，可选',
    `ack_at`      DATETIME(3)  NOT NULL COMMENT '确认时间',
    `starts_at`   DATETIME(3)  NOT NULL COMMENT '确认的是哪一轮（对应 alert_event.starts_at）',
    PRIMARY KEY (`fingerprint`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '告警确认：每个 fingerprint 最近一次';
