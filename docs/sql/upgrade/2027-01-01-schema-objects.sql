-- 结构体检组件期望、但基线脚本之外没有升级路径的对象（5 条）
--
-- 为什么单独一个升级脚本：CREATE TABLE IF NOT EXISTS 见到表就跳过，已经建好的库不会因为
-- 重跑 order.sql / stock.sql / alert.sql 而获得新加的约束与索引。MySQL 8 又不支持
-- ADD CONSTRAINT / ADD INDEX IF NOT EXISTS，所以这里用 information_schema 先判存，
-- 再决定建还是跳过。
--
-- 这 5 条一一对应服务里的体检组件（缺了服务照常启动，只是启动日志里报 MISSING）：
--   order_tbl      ck_order_kind          OrderKindAudit：kind 只允许 STOCK / POINT
--   stock_tbl      chk_stock_count        StockSchemaCheck：count 不许为负（最后一道兜底）
--   stock_ledger   chk_ledger_kind        StockSchemaCheck：kind 只允许 IN / OUT / ADJUST
--   stock_ledger   chk_ledger_delta       StockSchemaCheck：OUT 必须为负、其余非 0
--   release_record idx_release_image      ReleaseSchemaCheck：横跳史查询用 (image_tag, kind)
--
-- 幂等：重复执行不报错、不改数据。只加约束与索引，不动任何列。
-- scripts/check_upgrade_sql.py 会拿这 5 条与代码里的期望逐条比对（表、名字、括号内原文）。
--
-- 用法（各库分别执行，DATABASE() 决定落在哪个库）：
--   mysql -u<user> -p seata_order < docs/sql/upgrade/2027-01-01-schema-objects.sql
--   mysql -u<user> -p seata_stock < docs/sql/upgrade/2027-01-01-schema-objects.sql
--   mysql -u<user> -p alert       < docs/sql/upgrade/2027-01-01-schema-objects.sql
-- 不是本库的对象在 information_schema 里查不到，`@exists` 为 0 → 会尝试建表失败。
-- 所以按库拆成三条 `TABLE_SCHEMA` 判断：表不在本库就跳过，不报错。

-- order_tbl.ck_order_kind ----------------------------------------------------
SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'order_tbl');
SET @exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'order_tbl'
                  AND CONSTRAINT_NAME = 'ck_order_kind');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE order_tbl ADD CONSTRAINT ck_order_kind CHECK (BINARY kind IN (''STOCK'', ''POINT''))',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- stock_tbl.chk_stock_count ---------------------------------------------------
SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_tbl');
SET @exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_tbl'
                  AND CONSTRAINT_NAME = 'chk_stock_count');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE stock_tbl ADD CONSTRAINT chk_stock_count CHECK (count >= 0)',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- stock_ledger.chk_ledger_kind ------------------------------------------------
SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_ledger');
SET @exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_ledger'
                  AND CONSTRAINT_NAME = 'chk_ledger_kind');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_kind CHECK (kind IN (''IN'', ''OUT'', ''ADJUST''))',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- stock_ledger.chk_ledger_delta -----------------------------------------------
SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_ledger');
SET @exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_ledger'
                  AND CONSTRAINT_NAME = 'chk_ledger_delta');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE stock_ledger ADD CONSTRAINT chk_ledger_delta CHECK ((kind = ''OUT'' AND delta < 0) OR (kind <> ''OUT'' AND delta <> 0))',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- release_record.idx_release_image --------------------------------------------
-- 列顺序是 (image_tag, kind)：`?image=` 走最左前缀，反过来的 (kind, image_tag) 对
-- 单镜像查询完全没用。ReleaseSchemaCheck 连列顺序一起查，抄成反的顺序会被它指出来。
SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'release_record');
SET @exists := (SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'release_record'
                  AND INDEX_NAME = 'idx_release_image');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE release_record ADD KEY idx_release_image (image_tag, kind)',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
