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
    KEY idx_commodity_created (commodity_code, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='库存扣减幂等记录';
