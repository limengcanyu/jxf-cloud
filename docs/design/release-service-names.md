# release.sh 认的服务名：一张没人守的名单

## 一句话

`scripts/release.sh` 的 `--application` / `--services` / `--batch` 收的是服务名，但脚本里从来没有这份名单：`parse_service_list` 只做「去空白、去重、最多 20 个」，`--application` 连这层都没有，Deployment 名则靠 `${APPLICATION%-service}` 现推。拼错一个字母不会被任何一步拦住——它会在面板上多一条不属于任何服务的 `smoke_ok`，在值班眼里变成「这个服务读不到」。

## 后果是实的

改造前先取证，两条都是真跑的输出：

1. `./scripts/release.sh --application order-servic --dry-run --skip-rollout` **退出 0**，打印 `== 发布 order-servic（deploy=athena-order-servic，ns=athena…）`，接着「1/6 建静默（order-servic，30m）」、生成 `logs/release-order-servic-<ts>.json`、走完 6 步。配上 `--alert-url` 就会真的上报一条 `smoke_ok{application="order-servic"}`：面板上多一个幽灵服务，`order-service` 那条还停在上一轮，`AthenaSmokeFailed` 也不会因为这次发布而触发。
2. `./scripts/release.sh --status --services order-servic --alert-url …` **退出 0**，输出「最近一次发布：算不出（读不到 /release/history）」。这行字与「alert-service 挂了」一模一样——值班会去查服务、查上报链路，而真相只是名字拼错了。
3. 推导对两个平台组件是错的：`eureka-server` 推出 `athena-eureka-server`，`admin-server` 推出 `athena-admin-server`，而清单里叫 `athena-eureka` / `athena-admin`。`kubectl rollout status` 会 NotFound（这条会响），但 `--skip-rollout` 时一路静默走完。
4. 同一个推导在 `run_release` 与 `run_rollback` 里**各写一遍**，改一处漏一处时两边行为不一致。

## 判据

先把重复消掉：服务名与 Deployment 名收进一张表，推导整张删掉。

```text
KNOWN_SERVICES=(
  alert-service:athena-alert
  …
  eureka-server:athena-eureka
  admin-server:athena-admin
)
```

三个入口都过同一个函数：`--application`（发布/回滚时 `require_known_service`）、`--services`、`--batch`（`parse_service_list` 里逐个认）。认不出就 `die_usage` 退出 2，并把「认的是哪些」列出来。校验放在「最多 20 个服务」之后——「粘了 30 个进来」比「第一个就不认识」更像真原因，这条顺序是既有自检剧本逼出来的。

`scripts/check_release_services.py` 四条：

1. **硬**：表左列必须能在某个模块的 `spring.application.name` 去掉 `spring-cloud-` / `athena-` 前缀后找到（`api-docs` 的注册名就是 `athena-api-docs`，两种前缀都要认）。
2. **硬**：表右列必须是 `deploy/kubernetes/*.yaml` 里真的有的 `kind: Deployment` 的 `metadata.name`。
3. **硬**：反向——清单里每个 Deployment 都要被右列覆盖，否则那个服务用 `release.sh` 发布不了。
4. **硬**：`release.sh` 里不许再出现后缀推导（`DEPLOY="athena-$base"`、`${APPLICATION%-service}`）。扫之前先剥行注释：新表的注释里就写着「原来那条推导不成立」，不剥会报一条自己写给自己的错（`${APPLICATION#athena-}` 里的 `#` 前面没有空白，不会被误剥）。

## 修

- `scripts/release.sh`：加 `KNOWN_SERVICES`（9 行）+ `known_service_deploy()` / `require_known_service()`；`run_release` 与 `run_rollback` 两处推导换成查表；`parse_service_list` 在上限判完之后逐个认名字。
- `scripts/check_release_services.py`（新建）：上面四条 + `--selftest` 五种；接进 `scripts/verify.sh` 与 `.github/workflows/maven.yml`。
- `release.sh --self-check` 补三段（52 → 55）：拼错的服务名退出 2 且一条 kubectl 都没跑；`--services` 混一个错的退出 2、全对退出 0；`eureka-server` / `admin-server` 的落点是 `athena-eureka` / `athena-admin`。
- 文档：`README.md` 门禁段、`TESTING.md` 逐件说明与基线读数、`docs/design/README.md` 索引。

## 反向验证

| 动作 | 期望 |
| --- | --- |
| 表里 `order-service` 改成 `order-servic` | 1 条，列出配置里的 12 个服务名，指着 `order-servic` 不在里面 |
| 表里 `eureka-server:athena-eureka` 改成 `:athena-eureka-server` | 2 条（清单里没这个 Deployment + `athena-eureka` 没人指向） |
| 把推导加回一处 | 1 条「还留着后缀推导」 |
| 实跑 `--application order-servic --dry-run` | 退出 2，列出认的 9 个名字（改造前退出 0 并走完 6 步） |
| 实跑 `--application eureka-server --dry-run` | `deploy=athena-eureka`（改造前 `athena-eureka-server`） |
| `release.sh --self-check` | 55 段、527 条断言全过 |

## 明确不做

- **不归一化 `--application athena-order` 这类带前缀写法**：直接拒绝并列出规范名。接受它就得改上报的 `application` 标签，那会让面板上的值与 prometheus 的 `application`、告警的 `application="…"` 全部对不上——把「静默错标签」换成「一次就说清」更划算。
- **不做服务名的模糊匹配**（编辑距离、前缀补全）：拼错的原因很多，猜一个最像的反而更危险。
- **不校验 `--order` / `--stock` 这些地址**：那是冒烟目标，通不通由 `smoke.sh` 当场回答。
- **不把表搬进配置文件**：9 行、只给这个脚本用，拆出去只是多一个文件要对账（与第 103 件对 `ALL_DRILLS` 的判断一致）。

## 后续

名单随后从脚本里搬到了 `scripts/service-names.txt`：静默脚本（`silence.sh`）是同一份事实的第二个读者，它一出现名单就有了两个抄写点。见 [静默按 application 匹配，而静默脚本不认识这些名字](silence-service-names.md)。

## 本件结论

服务名在这条链上有四个出处：配置里的注册名、指标与告警的 `application` 标签、prometheus 的 `job_name`、以及发布脚本的入参。前三个由 `[service-names]` 守着，第四个此前是空的——而它恰好是唯一一个「人会手敲」的入口。把名单收成一张表、让两个方向都对上清单与配置，拼错就从「面板上多一行」变成「当场退出 2」。
