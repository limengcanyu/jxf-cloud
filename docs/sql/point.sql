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
    count          INT          NOT NULL COMMENT '变动值，正加负减',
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
