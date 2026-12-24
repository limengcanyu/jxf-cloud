-- 订单服务建表脚本（本地联调与集成测试共用）

CREATE TABLE IF NOT EXISTS order_tbl
(
    id             INT AUTO_INCREMENT PRIMARY KEY,
    user_id        VARCHAR(64)    NOT NULL COMMENT '下单用户',
    commodity_code VARCHAR(64)    NOT NULL COMMENT '商品/积分代码',
    count          INT            NOT NULL COMMENT '数量',
    money          DECIMAL(10, 2) NOT NULL COMMENT '金额，单价 5 元',
    kind           VARCHAR(16)    NULL COMMENT 'STOCK 扣库存 / POINT 走积分；NULL 是加列前的历史单',
    -- BINARY 让比较大小写敏感：列是 utf8mb4_0900_ai_ci，不加的话 'stock' 也会被放行
    CONSTRAINT ck_order_kind CHECK (BINARY kind IN ('STOCK', 'POINT'))
) COMMENT '订单表';

CREATE TABLE IF NOT EXISTS order_request
(
    id         BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    request_no VARCHAR(64) NOT NULL COMMENT '调用方生成的幂等键',
    order_id   INT         NULL COMMENT '受理后回填的订单号；为空说明还没走完',
    created_at DATETIME    NOT NULL COMMENT '创建时间',
    UNIQUE KEY uk_request_no (request_no)
) COMMENT '下单请求幂等记录';
