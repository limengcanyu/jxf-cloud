# 手册里的端点与方法 ↔ 代码里的映射

## 一句话

`docs/runbook.md` 给每条规则写了「第一眼看什么」，那是值班凌晨照着敲的东西；代码里的
`@GetMapping` / `@PostMapping` 是另一份。两份各自自洽，没有任何一步把它们放在一起看。

## 后果是实的

手册里的调用有三种写法，各自会以不同方式写错：

```
- **第一眼看**：`GET /alert/notify/retries?status=pending`
curl -s -X POST 'http://127.0.0.1:8085/alert/notify/retries/12/replay'
curl -s 'http://127.0.0.1:8031/stock/reconciler?live=true'
```

1. **方法写错**：`` `GET /alert/ack` `` 而代码是 `@PostMapping`。浏览器里直接开 URL 就是 GET，
   这是最容易踩的一种——回到 `405`，而去查 `405` 的人多半会先怀疑网关。
2. **路径写错**：`/release/latest` 与 `/release/last` 差一个字母，手工敲不出来，因为手册里就是错的。
3. **端口写错**：`http://127.0.0.1:8031/alert/ack`——端口和路径各自都对，拼起来 `404`。
   `[runbook]` 判的是「端口 ↔ `server.port`」和「`/actuator/<id>` ↔ `@Endpoint`」两件事，
   两者之间这一层没人接。

同一个坑还有一处：`/actuator/<id>` 的方法由 `@ReadOperation` / `@WriteOperation` /
`@DeleteOperation` 决定，`[runbook]` 只判了「这个 id 有 `@Endpoint`」。把 `point-expiry` 的
`@WriteOperation` 改成 `@ReadOperation`，手册里的 `POST /actuator/point-expiry` 就会变成 `405`。

## 判据

1. **硬**：手册里每个业务端点（`/actuator/*` 之外）都必须能在某个 Controller 的「类级 + 方法级」
   拼接路径里找到。`{id}` 这类路径变量匹配任意单段，所以手册写 `/alert/notify/retries/12/replay`
   能对上代码的 `/alert/notify/retries/{id}/replay`。
2. **硬**：手册写的 HTTP 方法必须与映射一致。`curl` 没有 `-X` 视为 GET；`@RequestMapping` 不带
   `method` 属性视为不限方法，跳过这一条（本仓只有 `AlertController` 一处）。
3. **硬**：手册里带端口的端点，路径必须落在**该端口对应的模块**里。端口到模块靠
   `application.yml` 的 `server.port` 反推；路径在别的模块里也算错，那说明端口写错了。
4. **硬**：`/actuator/<id>` 的方法要对得上 `@ReadOperation` / `@WriteOperation` /
   `@DeleteOperation`；Spring Boot 自带的那批（`health`、`metrics`、`prometheus` 等）没有
   `@Endpoint` 注解，按框架约定登记在脚本里的白名单，同样校验方法。

## 修

本仓当前**零条不一致**，这不是修 bug 的一件。加的是门禁：

- `scripts/check_runbook_methods.py`：四条判据 + `--selftest`。
- `scripts/verify.sh`、`.github/workflows/maven.yml`：接线，与其它 `check_*.py` 同序。

读数格式：

```
[runbook-methods] 手册端点 97 处（业务 63 / actuator 34、去重 57 条）、映射 66 条、actuator 端点 15 条、不一致 0 条
```

## 反向验证

改坏真仓库，看门禁报不报、报几条、报在哪一行：

| 改法 | 期望 | 实测 |
| --- | --- | --- |
| 手册 `` `POST /alert/ack` `` → `` `GET /alert/ack` ``（2 处出处） | 方法不符 2 条 | 2 条，第 613 / 650 行 |
| 手册 `:8031/stock/reconciler` → `:8011/`（3 处出处） | 端口不符 3 条 | 3 条，第 193 / 231 / 235 行 |
| 代码 `@GetMapping(path = "/reconciler")` → `@PostMapping` | 方法不符 3 条 | 3 条，第 193 / 231 / 235 行 |

三处出处报三条而不是合并成一条：值班看到的是「手册这一行」，合并会把其余两行留在原地。

自测 7 种（fixture 临时目录，含一个 8085 的 alert 模块与一个 8011 的 order 模块）：

1. 手册与映射一致 → 0 条。
2. 反引号写法把 POST 写成 GET → 1 条。
3. `curl` 的 `-X POST` 去掉（退化成 GET）→ 1 条。
4. 路径写错（`/alert/pendings`）→ 1 条。
5. 端口写错（`:8011/alert/pending`）→ 1 条。
6. actuator 把手写操作删掉，手册的 POST 没处落 → 1 条。
7. 控制器 `@PostMapping` 改 `@GetMapping` → 2 条（手册两处出处都报）。

## 明确不做

- **不判反向**（代码里有、手册没写）：端点值不值得写进应急手册是人的判断。本仓 66 条映射里
  大部分是业务主链路，不属于手册范围。
- **不判参数名**（`?status=pending` 的 `status`）：要解析 `@RequestParam`，而参数名写错在
  `required = false` 时是**静默忽略**，判出来的东西不如人工 review 划算。
- **不判外部系统地址**（`$ALERTMANAGER_URL/api/v2/status`）：Alertmanager 的 `/api/v2/*`
  不在本仓代码里，登记在 `EXTERNAL_VARS` 里跳过。
- **不判 `curl -d` 的 JSON 与 DTO 字段**：那是契约测试的范围，alert 侧已有真跑用例。
- **不判手册里「第一眼看」该看哪个端点**：那是语义判断，`[runbook]` 的锚点核对已经保证
  「规则 ↔ 小节」对得上，本节只管「小节里写的东西存不存在」。

## 本件结论

零条不一致，加了一层门禁。它的价值不在今天，在于下次有人改 `@RequestMapping` 或调服务端口时，
手册会在 CI 里先红一次，而不是等值班的人凌晨三点先怀疑服务挂了。
