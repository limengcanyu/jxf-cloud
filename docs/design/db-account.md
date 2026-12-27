# alert 读的是 `DB_USER`，清单给的是 `DB_USERNAME`

`monitor/athena-alert-service/src/main/resources/application.yml` 里：

```yaml
datasource:
  username: ${DB_USER:root}
  password: ${DB_PASSWORD:root}
```

而 `deploy/kubernetes/10-config.yaml` 的 Secret 只提供了 `DB_USERNAME` 与 `DB_PASSWORD`。差三个字母。

## 1. 后果：换账号这件事在 alert 身上静默不生效

在 k8s 下这三个事实同时成立：

1. alert 读 `${DB_USER:root}`，Secret 里没有 `DB_USER`，于是取默认值 —— **`root`**；
2. `DB_PASSWORD` 有注入，所以它拿 `root` + 真密码连上了库；
3. 其余四个服务（order / stock / point / user）读的是 `${DB_USERNAME:root}`，Secret 里有这个 key，注入生效。

于是健康检查全绿、告警回执照常落库，没有任何东西提示「这个服务的账号来源和别的服务不一样」。**等到把 Secret 的 `DB_USERNAME` 换成非 root 的那一天**（这正是该做的事），四个服务跟着换、只有 alert 还拿 root 连库——换账号这件事在它身上静默失效，而且失败方式是「什么都没发生」，不是「连不上」。

顺带还有一层：清单里的值本身是 `root`。`scripts/check_placeholders.py` 判的是「占位写法有没有换」，`root` 不是占位写法（`change-me`、空串才是），所以它永远绿。`deploy/kubernetes/placeholders.txt` 里当时写着「DB_USERNAME 是 root，属于『该换但不是占位写法』，不登记在这张表里，上线前手工确认」——一句留给人工的注释，没有判据。

## 2. 三处各维护同一份事实

| 事实 | 写在哪 | 写错了会怎样 |
| --- | --- | --- |
| 服务读哪个变量 | 每个服务的 `application.yml` 的 `${...}` | 读错名字 → 回退默认值，注入静默不生效 |
| 清单提供什么 | `10-config.yaml` 的 Secret `stringData` | 少一个 key → 服务回退默认值（同上）；`data:` 写法 → 人在清单里看不出是哪个账号 |
| 账号从哪来 | 仓库里原本没有 | 清单里凭空写一个用户名，没人知道它建过没有、权限是什么 |

三处各自单独看都「合法」，只有拿在一起比才看得出问题——和第 62 件 seata 配置、第 65 件 action 版本是同一族。

## 3. 处置：统一变量名、换成业务账号、账号有出处

改动四处：

- `monitor/athena-alert-service/.../application.yml`：`${DB_USER:root}` → `${DB_USERNAME:root}`，`${DB_PASSWORD:root}` → `${DB_PASSWORD:}`，与其余四个服务逐字一致；
- `deploy/kubernetes/10-config.yaml`：Secret 的 `DB_USERNAME: root` → `athena`；
- `docs/sql/account.sql`（新增）：建 `athena` 账号 + 对 `seata_order` / `seata_stock` / `seata_point` / `seata_user` / `alert` 五个库授 DML（不给 DDL），幂等可重复跑；
- `scripts/drill.sh` 两处 `DB_USER=root` → `DB_USERNAME=root`，`README.md` 里那句连接信息说明跟着改。

`scripts/check_db_account.py` 四条判据：

| # | 判据 | 为什么 |
| --- | --- | --- |
| 1 | `spring.datasource.username` 必须写成 `${VAR:默认}`，`VAR` 必须是清单 Secret 真提供的 key | 写死字符串、或读了别的名字，注入对它无效——alert 那个坑 |
| 2 | Secret 的 `DB_USERNAME` 不许是 `root` / `admin` / `sa` / `postgres` / `mysql` / `dba` / `sys` / `administrator` | 业务进程不该拿 DBA 账号跑，它一旦被注进 SQL 注错就是整库 |
| 3 | `DB_USERNAME` 与 `DB_PASSWORD` 必须成对，且不许同值 | 缺密码 = 靠驱动默认值连库；同值 = 把密码写进了用户名 |
| 4 | `DB_USERNAME` 的值必须在 `docs/sql/account.sql` 里有一条 `CREATE USER` | 账号要有出处，不能是清单里凭空写的名字 |

判据 1 只看 `datasource:` 块内的 `username`——eureka 客户端下也有同名 key，那是注册中心的账号，跟库无关。豁免写 `# db-account-ok: 原因`（同时跳过判据 2 与 4：管理员账号是库自带的，没有「建账号」这一步）。

## 4. 实测

- 改之前跑（真实状态）：`[db-account] 5 处 datasource.username，清单账号 root，account.sql 里 0 个账号` + 3 条 FAILED（alert 读 `DB_USER`、Secret 是 `root`、account.sql 不存在）；
- 改之后：`[db-account] 5 处 datasource.username，清单账号 athena，account.sql 里 1 个账号` + `OK`；
- `--selftest` 十一种情形：一致 / 读 `DB_USER` / 用户名写死 / Secret 是 root / root 带豁免 / 缺 DB_PASSWORD / 密码与用户名同值 / 账号在 account.sql 里没有 / account.sql 不存在 / Secret 用 `data:` / eureka 下的 username 不误报。

反向验证三条，各改一处跑完还原：

| # | 改什么 | 结果 |
| --- | --- | --- |
| 1 | `account.sql` 里账号名改成 `athena2` | `rc=1`：`清单用 athena 连库，但这里没有它的 CREATE USER（现有：athena2）` |
| 2 | Secret 删掉 `DB_PASSWORD` | `rc=1`：`用户名有了、密码没有，就会靠驱动默认值连库` |
| 3 | Secret 的 `DB_PASSWORD` 改成 `athena` | `rc=1`：`DB_PASSWORD 与 DB_USERNAME 同值（athena）` |

## 5. 明确不做

- **不改 `application.yml` 里 `${DB_USERNAME:root}` 的默认值**：本地开发连的就是本机 MySQL 的 root，改默认值会让本机起服务直接连不上。默认值只在「没有注入」时才生效，而 k8s 里注入是必给的（判据 3 守成对），所以默认值不会在生产路径上抢走账号。真正要守的是「读的名字对不对」——判据 1。
- **不给 alert 单独一个账号**：同一个应用矩阵、同一套库权限，按服务拆账号只会让 `account.sql` 长出五份几乎一样的 GRANT；等真出现「某个服务只该读某库」的需求再拆。
- **不校验 GRANT 的明细**（脚本不去解析 `SELECT, INSERT, UPDATE, DELETE`）：权限对不对要连上库问 `SHOW GRANTS`，静态门禁只能判「有没有这个账号」。这条明确留给上线检查清单。
- **不把这条并进 `check_placeholders.py`**：那个脚本判「占位写法有没有换」，判据是「这个值看起来像不像占位」；账号判的是「这个值是不是 DBA、有没有出处」，两者的输入与豁免语义都不同。
- **不改 `OrderKindAudit` 的 DDL 走哪条路**：`ALTER TABLE order_tbl ADD CONSTRAINT` 是人工动作，用业务账号跑会报权限不足——这是有意的，DDL 该由发布窗口执行，不在服务进程里发生。
