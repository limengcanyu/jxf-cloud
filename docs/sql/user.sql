-- 用户服务库：登录账号
CREATE DATABASE IF NOT EXISTS `seata_user` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

USE `seata_user`;

DROP TABLE IF EXISTS `sys_user`;
CREATE TABLE `sys_user`
(
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    `tenant_id`   VARCHAR(32)     NOT NULL DEFAULT 'T000001' COMMENT '租户ID',
    `company_id`  VARCHAR(32)     NOT NULL DEFAULT 'C000001' COMMENT '公司ID',
    `user_id`     VARCHAR(32)     NOT NULL COMMENT '业务用户ID，写入 token',
    `username`    VARCHAR(64)     NOT NULL COMMENT '登录名',
    `password`    VARCHAR(100)    NOT NULL COMMENT 'BCrypt 口令哈希',
    `nickname`    VARCHAR(64)              DEFAULT NULL COMMENT '昵称',
    `status`      TINYINT         NOT NULL DEFAULT 1 COMMENT '1 启用，0 禁用',
    `create_time` DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tenant_username` (`tenant_id`, `username`),
    KEY `idx_user_id` (`user_id`)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4 COMMENT ='登录账号';

-- 初始账号：admin / 123456，上线前请修改口令
INSERT INTO `sys_user` (`tenant_id`, `company_id`, `user_id`, `username`, `password`, `nickname`, `status`)
VALUES ('T000001', 'C000001', 'U000001', 'admin',
        '$2a$10$T481k8HSUgl4SaCXnTz69eBWokK45eNTX0fJH0jlUhRFOPMVuSvIm', '管理员', 1);