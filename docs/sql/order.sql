-- 订单服务建表脚本（本地联调与集成测试共用）

CREATE TABLE IF NOT EXISTS order_tbl
(
    id             INT AUTO_INCREMENT PRIMARY KEY,
    user_id        VARCHAR(64)    NOT NULL COMMENT '下单用户',
    commodity_code VARCHAR(64)    NOT NULL COMMENT '商品/积分代码',
    count          INT            NOT NULL COMMENT '数量',
    money          DECIMAL(10, 2) NOT NULL COMMENT '金额，单价 5 元'
) COMMENT '订单表';
