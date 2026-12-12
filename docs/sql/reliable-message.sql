-- 可靠消息组件建表脚本：本地消息表（outbox）+ 消费去重表
-- 每个启用 athena-component-reliable-message 的服务执行一次

CREATE TABLE IF NOT EXISTS athena_outbox_message
(
    id            BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    message_id    VARCHAR(64)  NOT NULL COMMENT '业务消息唯一 ID，消费端幂等键',
    topic         VARCHAR(128) NOT NULL COMMENT '业务主题，由 MessageSender 解释',
    payload       LONGTEXT     NOT NULL COMMENT '消息体，调用方自行序列化',
    status        VARCHAR(16)  NOT NULL COMMENT 'PENDING / SENDING / SENT / FAILED',
    owner         VARCHAR(128) NULL COMMENT '当前投递实例，用于回收僵死任务',
    retry_count   INT          NOT NULL DEFAULT 0 COMMENT '已重试次数',
    next_retry_at DATETIME(3)  NOT NULL COMMENT '最早可再次投递时间',
    last_error    VARCHAR(512) NULL COMMENT '最近一次失败原因',
    created_at    DATETIME(3)  NOT NULL,
    updated_at    DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_message_id (message_id),
    KEY idx_status_next_retry (status, next_retry_at),
    -- 归档按 SENT + updated_at 删：缺这个索引每批都要扫全部 SENT 行
    KEY idx_status_updated (status, updated_at)
) COMMENT '本地消息表';

CREATE TABLE IF NOT EXISTS athena_consumed_message
(
    id          BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    consumer    VARCHAR(128) NOT NULL COMMENT '消费方标识，通常是服务名+处理器名',
    message_id  VARCHAR(64)  NOT NULL COMMENT '消息唯一 ID',
    consumed_at DATETIME(3)  NOT NULL,
    UNIQUE KEY uk_consumer_message (consumer, message_id),
    KEY idx_consumed_at (consumed_at)
) COMMENT '消费去重表';
