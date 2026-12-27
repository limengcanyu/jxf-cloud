# 建库脚本

仓库里没有 Flyway / Liquibase，也没有 `spring.sql.init`：库、表、账号全靠按顺序手工跑本目录的脚本。CI 不跑这些（它用 Testcontainers 每个 IT 现起一个空库，表由测试自己建），所以**线上第一次部署、以及本地要用真实库联调时，这一页就是唯一的说明**。

## 顺序

1. `account.sql` —— 建五个库 + 建业务账号 + 授权（`athena`，只给 `SELECT, INSERT, UPDATE, DELETE`）。k8s 清单 Secret 里的 `DB_USERNAME` / `DB_PASSWORD` 指向的就是这个账号，见 [alert 读的是 DB_USER，清单给的是 DB_USERNAME](../design/db-account.md)。**先跑它**，否则后面的脚本和 Pod 都没有库可连。
2. 按服务跑表脚本，跑在哪个库里由服务自己的 `spring.datasource.url` 决定：

   | 脚本 | 库（默认） | 用它的服务 |
   | --- | --- | --- |
   | `order.sql` | `seata_order` | `athena-order-service` |
   | `stock.sql` | `seata_stock` | `athena-stock-service` |
   | `point.sql` | `seata_point` | `athena-point-service` |
   | `user.sql` | `seata_user` | `athena-user-service`（脚本自带 `CREATE DATABASE` + `USE`） |
   | `alert.sql` | `alert` | `athena-alert-service` |
   | `reliable-message.sql` | 每个启用可靠消息的服务自己的库 | order / point 等用到 outbox 的服务，**每库各跑一次** |

3. `upgrade/` 下的脚本是给**已经建好的库**打的增量。表脚本全是 `CREATE TABLE IF NOT EXISTS`，见到表就整段跳过——所以后来补的索引、加宽过的列、新增的唯一键都不会自己出现，得单独写一份 `upgrade/<日期>-<主题>.sql` 并在发布窗口跑。现有：`2026-12-24-archive-index.sql`（库存三张表的 `created_at` 单列索引，归档 SQL 拿它做定位键）。

## 重复执行

所有脚本都是幂等的（`IF NOT EXISTS` / `CREATE USER IF NOT EXISTS` / `GRANT` 可重入），跑两遍不会报错，也不会把已有数据清掉。没有任何 `DROP`。

## 账号

`account.sql` 里的密码是 `change-me` 占位值，按 [上线前会漏换的那几个值](../design/k8s-placeholders.md) 的口径在上线前与 Secret 一起换掉。改账号名或密码要三处一起改：`account.sql`、清单 Secret、各服务的 `application.yml`（变量名必须与 Secret 的 key 逐字一致，`scripts/check_db_account.py` 会拦）。