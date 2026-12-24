-- 库存库（默认 seata_stock）：商品库存
-- 与 docs/Seata/db.sql 里的 stock_tbl 定义保持一致，额外加一条 CHECK：
-- 超卖是这套系统里最贵的一类错误，交给数据库兜底，应用层漏了也写不进负数。
CREATE TABLE IF NOT EXISTS stock_tbl
(
    id             INT UNSIGNED NOT NULL AUTO_INCREMENT,
    commodity_code VARCHAR(255) NOT NULL COMMENT '商品编码',
    count          INT          NOT NULL DEFAULT 0 COMMENT '剩余库存',
    PRIMARY KEY (id),
    UNIQUE KEY uk_commodity_code (commodity_code),
    CONSTRAINT chk_stock_count CHECK (count >= 0)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='商品库存';

INSERT INTO stock_tbl(commodity_code, count)
VALUES ('product-1', 100),
       ('product-2', 100)
ON DUPLICATE KEY UPDATE count = count;

-- 扣减幂等记录：deduct_no 由调用方生成，插进去才算「这次扣减是我的」
-- 与 point_flow.uk_message_id 同类做法：唯一键比任何「先查再插」的判断都可靠
CREATE TABLE IF NOT EXISTS stock_deduct
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    deduct_no      VARCHAR(64)  NOT NULL COMMENT '调用方幂等键',
    commodity_code VARCHAR(255) NOT NULL,
    count          INT          NOT NULL COMMENT '本次扣减数量',
    created_at     DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_deduct_no (deduct_no),
    KEY idx_commodity_created (commodity_code, created_at),
    KEY idx_created_at (created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='库存扣减幂等记录';

-- 库存账本：每笔变动一行，带变动后的余额快照（见 docs/design/stock-ledger.md）
-- 记 balance_after 而不只记 delta，是为了「账链」——相邻两笔的差必须等于本笔 delta，
-- 一断就能定位到具体 id；末笔的快照与 stock_tbl.count 直接比对就是账实相符，不需要期初也能判。
CREATE TABLE IF NOT EXISTS stock_ledger
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    commodity_code VARCHAR(255)    NOT NULL COMMENT '商品编码',
    kind           VARCHAR(16)     NOT NULL COMMENT 'IN 入库 / OUT 出库 / ADJUST 调整',
    delta          INT             NOT NULL COMMENT '带符号变动，OUT 为负',
    balance_after  INT             NOT NULL COMMENT '本笔之后的库存快照',
    ref_no         VARCHAR(64)     NOT NULL COMMENT '来源单号：OUT 用 deduct_no，期初用 opening-<商品>',
    created_at     DATETIME(3)     NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_kind_ref (kind, ref_no),
    KEY idx_commodity_id (commodity_code, id),
    KEY idx_created_at (created_at),
    CONSTRAINT chk_ledger_kind CHECK (kind IN ('IN', 'OUT', 'ADJUST')),
    CONSTRAINT chk_ledger_delta CHECK ((kind = 'OUT' AND delta < 0) OR (kind <> 'OUT' AND delta <> 0))
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='库存账本';

-- 人工调整凭据：盘点发现账实不符时，账本只记「差了多少」，记不下「谁改的、为什么」。
-- 与 point_adjust 同族：adjust_no 是幂等键，before/after 一起留，事后不用回放账链才能看懂这一笔。
CREATE TABLE IF NOT EXISTS stock_adjust
(
    id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    adjust_no      VARCHAR(64)  NOT NULL COMMENT '调用方幂等键（盘点单号）',
    commodity_code VARCHAR(255) NOT NULL,
    target_count   INT          NOT NULL COMMENT '盘点出来的实际数，调整后就是库存',
    delta          INT          NOT NULL COMMENT '本次变动，与目标的差，非 0',
    balance_before INT          NOT NULL,
    balance_after  INT          NOT NULL COMMENT '调整后的库存，等于 target_count',
    reason         VARCHAR(200) NOT NULL COMMENT '为什么调',
    operator       VARCHAR(64)  NOT NULL COMMENT '谁调的',
    created_at     DATETIME(3)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_adjust_no (adjust_no),
    KEY idx_commodity_created (commodity_code, created_at),
    KEY idx_created_at (created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='库存人工调整凭据';

-- 开账：给还没有账的商品补一条 IN 期初，balance_after 取当下余额。
-- NOT EXISTS 让它幂等；它不追溯历史——开账之前发生过的扣减没有余额快照，补不出来，
-- 对账的「扣减无账」也以每个商品的开账时间为下界，不把开账前的扣减报成漏账。
INSERT INTO stock_ledger (commodity_code, kind, delta, balance_after, ref_no, created_at)
SELECT s.commodity_code, 'IN', s.count, s.count, CONCAT('opening-', s.commodity_code), NOW(3)
FROM stock_tbl s
WHERE s.count > 0
  AND NOT EXISTS (SELECT 1 FROM stock_ledger l WHERE l.commodity_code = s.commodity_code);
