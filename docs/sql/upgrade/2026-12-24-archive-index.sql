-- 库存三张表的 created_at 单列索引（归档 SQL 的定位键）
--
-- 为什么单独一个升级脚本：CREATE TABLE IF NOT EXISTS 见到表就跳过，已经建好的库
-- 不会因为重跑 stock.sql 而获得新索引。MySQL 8 又不支持 ADD INDEX IF NOT EXISTS，
-- 所以这里用 information_schema.STATISTICS 先判断，再决定建还是跳过。
--
-- 幂等：重复执行不报错、不改数据。只加索引，不动任何列与约束。
-- 跨库安全：先判表在不在本库（`@has_table`），不在就跳过——同一个目录里的脚本会被
-- 顺手在别的库上跑一遍，一条 `ALTER TABLE stock_ledger` 在 alert 库里就是 1146。
-- 参见 docs/design/stock-archive-index.md。
--
-- 用法：mysql -u<user> -p seata_stock < docs/sql/upgrade/2026-12-24-archive-index.sql

SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_ledger');
SET @exists := (SELECT COUNT(*)
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'stock_ledger'
                  AND INDEX_NAME = 'idx_created_at');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE stock_ledger ADD KEY idx_created_at (created_at)',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_deduct');
SET @exists := (SELECT COUNT(*)
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'stock_deduct'
                  AND INDEX_NAME = 'idx_created_at');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE stock_deduct ADD KEY idx_created_at (created_at)',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @has_table := (SELECT COUNT(*) FROM information_schema.TABLES
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'stock_adjust');
SET @exists := (SELECT COUNT(*)
                FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'stock_adjust'
                  AND INDEX_NAME = 'idx_created_at');
SET @sql := IF(@has_table > 0 AND @exists = 0,
               'ALTER TABLE stock_adjust ADD KEY idx_created_at (created_at)',
               'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
