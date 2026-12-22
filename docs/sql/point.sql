-- 积分库（默认 seata_point）：账户余额 + 入账流水
-- 消费 order.created 入账依赖 uk_message_id 做业务级幂等，依赖 uk_point_code 做 upsert
CREATE TABLE IF NOT EXISTS point_tbl
(
    id         INT UNSIGNED NOT NULL AUTO_INCREMENT,
    point_code VARCHAR(64)  NOT NULL COMMENT '积分账户，下单场景取 userId',
    count      INT          NOT NULL DEFAULT 0 COMMENT '积分余额',
    PRIMARY KEY (id),
    UNIQUE KEY uk_point_code (point_code)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='积分账户';

-- 流水是审计凭证，不能归档：uk_message_id 是比消费去重表更长久的一层幂等
CREATE TABLE IF NOT EXISTS point_flow
(
    id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    message_id VARCHAR(128) NOT NULL COMMENT '来源消息标识，如 order-created:123',
    point_code VARCHAR(64)  NOT NULL,
    count      INT          NOT NULL COMMENT '本次变动积分，入账为正、人工扣减为负',
    order_id   INT          NULL COMMENT '来源订单，人工补发时可为空',
    created_at DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_message_id (message_id),
    KEY idx_point_code_created (point_code, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='积分流水';

-- 人工调账审计：改余额必须留痕，且同步写一条 point_flow 让对账恢复
CREATE TABLE IF NOT EXISTS point_adjust
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    adjust_no      VARCHAR(64)  NOT NULL COMMENT '调用方幂等键',
    point_code     VARCHAR(64)  NOT NULL,
    count          INT          NOT NULL COMMENT '变动值，正加负减；COMPENSATE 是申请值，REPAIR 是算出来的差额',
    mode           VARCHAR(16)  NULL COMMENT '调账方式：COMPENSATE/REPAIR；本次改动前的老行为 NULL',
    balance_before INT          NOT NULL,
    balance_after  INT          NOT NULL,
    reason         VARCHAR(200) NOT NULL,
    operator       VARCHAR(64)  NOT NULL,
    created_at     DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_adjust_no (adjust_no),
    KEY idx_point_code_created (point_code, created_at),
    KEY idx_point_code_id (point_code, id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='积分人工调账审计';

-- 积分批次：余额是批次剩余量之和，扣减按「先到期先扣」。expire_at 为 NULL 表示永不过期
CREATE TABLE IF NOT EXISTS point_lot
(
    id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    point_code VARCHAR(64)   NOT NULL,
    message_id VARCHAR(128)  NOT NULL COMMENT '来源流水，一笔入账一个批次',
    count      INT           NOT NULL COMMENT '本批总量，正数',
    remaining  INT           NOT NULL COMMENT '本批剩余，扣减/过期后减少，不小于 0',
    expire_at  DATETIME(3)   NULL COMMENT '到期时间，NULL 表示永不过期',
    created_at DATETIME(3)   NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_lot_message (message_id),
    KEY idx_point_expire (point_code, expire_at),
    KEY idx_expire (expire_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='积分批次';

CREATE TABLE IF NOT EXISTS point_idempotency_conflict
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    kind           VARCHAR(16)  NOT NULL COMMENT 'DEDUCT/ADJUST/CREDIT',
    biz_key        VARCHAR(128) NOT NULL COMMENT '被复用的幂等键',
    expected_code  VARCHAR(64)  NOT NULL COMMENT '库里那一笔的账户',
    expected_count INT          NOT NULL COMMENT '库里那一笔的数量',
    actual_code    VARCHAR(64)  NOT NULL COMMENT '本次请求的账户',
    actual_count   INT          NOT NULL COMMENT '本次请求的数量',
    created_at     DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_kind_created (kind, created_at),
    KEY idx_biz_key (biz_key),
    -- 归档按 created_at 扫保留窗口；(kind, created_at) 最左前缀是 kind，服务不了只按时间的范围。
    KEY idx_created (created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='幂等键冲突明细：同一把钥匙被用来记另一笔账';

-- 存量回填：上线时 point_lot 为空，必须为已有余额补一个批次，否则对账第三条检查会全线告警。
-- 不按流水逐条回填：有扣减的账户里「正流水合计」大于余额，回填后批次合计仍不等于余额。
-- 因此每个「完全没有批次」的账户按当前余额建一个永不过期批次。
-- 可执行版本在 deploy/kubernetes/45-point-backfill.yaml（ConfigMap + 一次性 Job），由部署时执行一次，
-- 不放进应用启动流程：滚动发布会重复执行。
