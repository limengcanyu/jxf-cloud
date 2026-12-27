-- 业务账号：k8s 清单里的 DB_USERNAME 指向它，业务服务不拿 root 连库。
--
-- 为什么单独一份：清单 `deploy/kubernetes/10-config.yaml` 的 Secret 只写了一个用户名，
-- 这个名字从哪来、能干什么，在仓库里原本没有任何出处。scripts/check_db_account.py 会拿
-- Secret 里的 DB_USERNAME 回这里找 CREATE USER，找不到就红——账号不能是清单里凭空写的。
--
-- 执行顺序：本文件幂等，可以在跑各库建表脚本（docs/sql/order.sql 等）之前或之后执行。
-- 权限：只给 DML（SELECT / INSERT / UPDATE / DELETE）。建表、加索引、ALTER 都归发布窗口，
-- 用有 DDL 权限的账号执行——`OrderKindAudit` 那个 `ALTER TABLE order_tbl ADD CONSTRAINT`
-- 是人工动作，用业务账号跑会直接报权限不足，这正是想要的：DDL 不该在服务进程里悄悄发生。
-- 密码：占位值，与清单 Secret 里的 DB_PASSWORD 一起在上线前替换，不要提交真实密码。

CREATE DATABASE IF NOT EXISTS `seata_order` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `seata_stock` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `seata_point` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS `seata_user` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
-- alert 服务（monitor/athena-alert-service）的库名就叫 alert
CREATE DATABASE IF NOT EXISTS `alert` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;

-- 主机部分写成 '%'：Pod 的 IP 每次都不同，按 IP 授权等于每次发布都要改一次授权。
CREATE USER IF NOT EXISTS 'athena'@'%' IDENTIFIED BY 'change-me';

GRANT SELECT, INSERT, UPDATE, DELETE ON `seata_order`.* TO 'athena'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `seata_stock`.* TO 'athena'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `seata_point`.* TO 'athena'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `seata_user`.* TO 'athena'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON `alert`.* TO 'athena'@'%';

FLUSH PRIVILEGES;
