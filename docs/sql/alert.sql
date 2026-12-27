-- 告警回执：Alertmanager webhook 记账 + 值班确认。
-- 由 athena-alert-service 使用，建库与建表顺序见 docs/sql/README.md；
-- 库名默认 alert（`spring.datasource.url` 里写的就是它），账号见 docs/sql/account.sql。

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

-- 出站通知的重投队列：首发失败才写一行，发成功即删；到上限转 DEAD 等人工。
-- 一行 = 一条「还没发出去」或「发不出去」的通知，规模由失败量决定，不随告警总量增长。
CREATE TABLE IF NOT EXISTS `alert_notify_retry`
(
    `id`              BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `channel`         VARCHAR(16)  NOT NULL DEFAULT 'webhook' COMMENT '通道，现在只有 webhook；留列是为了以后接第二个通道不用重建唯一键',
    `fingerprint`     VARCHAR(64)  NOT NULL COMMENT '告警指纹',
    `alert_name`      VARCHAR(128) NOT NULL COMMENT '告警名，排障时不用回查 alert_event',
    `kind`            VARCHAR(16)  NOT NULL COMMENT 'firing / resolved，与指标标签同口径',
    `starts_at`       DATETIME(3)  NOT NULL COMMENT '本轮开始时间，与 alert_event.starts_at 同义',
    `payload`         MEDIUMTEXT   NOT NULL COMMENT '首发时序列化好的报文原文，重投原样发（签名才对得上）',
    `status`          VARCHAR(16)  NOT NULL COMMENT 'PENDING 待重投 / DEAD 到上限',
    `attempts`        INT          NOT NULL COMMENT '已失败次数，含首发失败那一次',
    `next_attempt_at` DATETIME(3)  NOT NULL COMMENT '下次可发时间，兼作抢占租约',
    `last_error`      VARCHAR(512) DEFAULT NULL COMMENT '最近一次失败原因，截断存',
    `created_at`      DATETIME(3)  NOT NULL COMMENT '首发失败的时间',
    `updated_at`      DATETIME(3)  NOT NULL COMMENT '最近一次尝试的时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_retry_target` (`channel`, `fingerprint`, `starts_at`, `kind`),
    KEY `idx_retry_due` (`status`, `next_attempt_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '告警通知重投队列：发成功即删，只留待发与死信';

-- 发布记录：一次发布冒烟一行，monitor/athena-alert-service 的 /release/report 写入
CREATE TABLE IF NOT EXISTS release_record (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  application VARCHAR(128) NOT NULL COMMENT '服务名，同时是 metric 标签',
  kind VARCHAR(16) NOT NULL DEFAULT 'release' COMMENT '记录类型：release 发布冒烟 / rollback 回滚收尾',
  started_at DATETIME(3) NULL COMMENT '冒烟开始时间',
  finished_at DATETIME(3) NOT NULL COMMENT '冒烟结束时间',
  smoke_ok TINYINT(1) NOT NULL COMMENT '1 通过 / 0 失败',
  request_no VARCHAR(128) NULL COMMENT '冒烟下单请求号',
  order_id VARCHAR(64) NULL COMMENT '冒烟下出来的订单号',
  passed INT NOT NULL COMMENT '通过断言数',
  failed INT NOT NULL COMMENT '失败断言数',
  report_json MEDIUMTEXT NULL COMMENT '报告原文（smoke.sh --report）',
  ticket_path VARCHAR(512) NULL COMMENT '发布单路径（release.sh --ticket），只存指针不存正文',
  image_tag VARCHAR(512) NULL COMMENT '发布出去/回滚后实际运行的镜像（containers[0].image 原样）',
  revision VARCHAR(64) NULL COMMENT 'deployment revision（回滚记录里是回滚后的）',
  operator VARCHAR(128) NULL COMMENT '发版/回滚的人（release.sh 解析后的名字），可空',
  environment VARCHAR(120) NULL COMMENT '发布/回滚所在环境（kubectl context 名），可空',
  trigger_note VARCHAR(200) NULL COMMENT '这次是怎么发起的（CI pipeline / cron / 一条命令），可空',
  batch_no VARCHAR(64) NULL COMMENT '同一次上线的变更单号（release.sh --batch-no），可空：加这列之前的老记录没有',
  received_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '入库时间',
  KEY idx_release_app_finished (application, finished_at DESC),
  KEY idx_release_finished (finished_at DESC),
  -- 按镜像查记录：「横跳史」(?kind=rollback&image=，故意不带 application) 与 ?image=
  -- 都是 image_tag 精确匹配；已有两个索引都不以它打头，没这条就是全表扫。
  -- 顺序不能反：?image= 允许不给 kind，以 kind 打头的索引在那条上用不上。
  -- 已有库不会因为改了这里就自动加索引，按 docs/design/release-image-index.md 第 4 节手工 ALTER 一次。
  KEY idx_release_image (image_tag, kind),
  -- 按批查「每个服务最近一条」：batch_no 打头把范围圈到这批的几十行，application 再分服务。
  -- 加这列之前的老记录 batch_no 为 NULL，按批查永远读不到它们（那时没有批次概念，不补号）。
  KEY idx_release_batch (batch_no, application)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '发布冒烟记录';
