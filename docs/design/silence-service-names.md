# 静默按 application 匹配，而静默脚本不认识这些名字

## 一句话

`scripts/silence.sh` 的 `start` / `status` / `stop` 收 `<application>`，建出来的是一条 `application="<名字>"` 的 matcher。Alertmanager 收下这条静默不会校验这个值存不存在——名字拼错时静默「生效中」，但一条告警都匹配不到。脚本自己也一路成功：`start` 打印「== 静默已生效（order-servic）」，退出 0，还贴心地给出 `stop order-servic` 的命令。

## 后果是实的

用一个只回 200 的假 Alertmanager 实测（`ALERTMANAGER_URL=http://127.0.0.1:19093`）：

```
$ ./scripts/silence.sh start order-servic --for 5m
== 静默已生效（order-servic）
   id      : stub-1
   匹配     : application='order-servic'
   结束     : 2027-01-02 10:59:32（5 分钟后，北京时间）
   解除     : ./scripts/silence.sh stop order-servic
EXIT=0
```

发布窗口里值班按这条静默去压噪音：真实告警照发（`application` 标签只有 12 个真实取值，`order-servic` 不在其中），而屏幕上「已静默」让人以为压住了。这比不建静默更危险——不建的时候人会盯着告警，建了之后人就不看了。

`status order-servic` 也退出 0，输出「== order-servic 没有生效中的静默」。这句话与「这个服务真的没静默」完全一样，读的人会去查服务或查上报，而真相是名字错了。

第 105 件给 `release.sh` 加了名单，但 `release.sh` 建静默是**调 `silence.sh`**（`SILENCE_CMD`）——名单加在 `release.sh` 里，`silence.sh` 这个独立入口照样不知情：值班直接敲 `silence.sh start <手打的名字>`，或者把名字从告警邮件里抄过来抄错，都绕过 `release.sh` 的校验。

## 判据

名单只有一份，两个脚本读同一个文件：`scripts/service-names.txt`（每行「服务名 Deployment名」）。

- `release.sh`：从文件构建 `KNOWN_SERVICES`（不再内联数组）；文件读不到时 `require_known_service` 报「读不到服务名名单」退出 2，**不退化成「什么都接受」**——那样这个守卫等于不存在。
- `silence.sh`：新增 `SERVICE_NAMES_FILE` 与 `require_known_app`，`start`（护栏之后、发请求之前）、`status`、`stop`（仅在按名字撤时；`--id` 是人手指定的，不查名字）三处校验。认不出退出 2 并列出名单。

`scripts/check_release_services.py` 从四条扩到八条：

1. **硬**：名单文件在，且至少一行解析出来。
2. **硬**：左列必须能在某模块 `spring.application.name` 去前缀（`spring-cloud-` / `athena-`）后找到。
3. **硬**：右列必须是清单里真有的 `kind: Deployment` 的 `metadata.name`。
4. **硬**：反向——清单里每个 Deployment 都要被右列覆盖。
5. **硬**：`release.sh` 里不许再出现后缀推导（`DEPLOY="athena-$base"`、`${APPLICATION%-service}`）。
6. **硬**：`release.sh` 与 `silence.sh` 都必须读同一条 `service-names.txt`。
7. **硬**：两个脚本都不许内联副本——`release.sh` 里不许有 `名字:athena-xxx` 表行；`silence.sh` 里不许出现 `athena-` 字面（它只需要服务名，写了 Deployment 名就是在脚本里又存一份对不上账的事实）。
8. **硬**：读了要真的校验——`require_known_service` 在 `release.sh` 里至少 4 次（1 定义 + `--application` / `--services` / `--batch` 三个入口），`require_known_app` 在 `silence.sh` 里至少 4 次（1 定义 + `start` / `status` / `stop`）。只留 `SERVICE_NAMES_FILE=` 却删掉调用，判据 6 照样过，而拼错的名字又能一路建静默。

扫之前一律先剥行注释：两个脚本的注释里都写着「这份名单是唯一的一份」「原来那条 `${APPLICATION%-service}` 不成立」，不剥会把说明文字当代码自报。`${APPLICATION#athena-}` 里的 `#` 前面没有空白，不会被误剥。

## 修

- 新增 `scripts/service-names.txt`（9 行 + 头部说明为什么是表、为什么要独立成文件）。
- `scripts/release.sh`：`KNOWN_SERVICES` 改为读文件；`require_known_service` 加「名单为空」分支。
- `scripts/silence.sh`：`require_known_app`、三处调用、头部约定补一条；用法说明不改（`start <application>` 语义没变）。
- `scripts/check_release_services.py`：判据 1→8，自测 5→10 种。
- `scripts/tests/silence_selftest.py`：13 → 22 条（假 Alertmanager 加请求计数，钉住「拼错的名字一个请求都不发」）。
- `scripts/verify.sh` 的 `[silence]` 段补 4 条静态断言：三个入口指向必然连不上的端口时仍退出 2（真发了请求会先失败退出 1，退出码区分得开）、说了后果、`grep` 到同一份名单。

## 反向验证

| 动作 | 期望 |
| --- | --- |
| 名单里 `order-service` 改成 `order-servic` | 1 条，列出配置里的 12 个服务名 |
| 删掉 `silence.sh` 的 `start` 入口那行校验 | 1 条「只出现 3 次（至少 4 次）」 |
| `release.sh` 里内联一份 `order-service:athena-order` | 1 条「又内联了一份名单」 |
| 实跑 `silence.sh start order-servic`（改造前/后） | 改造前退出 0 且「已生效」；改造后退出 2、列出 9 个规范名、零请求 |
| 自测 | `silence_selftest.py` 22 条全过；`--selftest` 10 种全过 |

## 明确不做

- **不把 `silence.sh` 的名单参数化成「任何字符串都行 + 警告」**：静默的错误方向只有一个（以为压住了），警告会被窗口期的噪音盖掉；退出 2 才会让人当场改对。
- **不校验 `--id`**：那是 Alertmanager 给的 id，人手指定。
- **不让 `silence.sh` 读 Deployment 名**：静默只需要 `application`；让它知道 `athena-xxx` 等于在静默侧又存一份部署事实（判据 7 明令禁止）。
- **不把名单做成 YAML**：两个 bash 脚本 + 一个 Python 门禁，一行两列的纯文本最省事，也能直接 `awk`。
- **不做「静默生效但零匹配」的运行时探测**：那要查 Prometheus 里 `ALERTS{alertname=…}` 的标签集合，属于运行期判断（与第 105 件对内存 limit 的判断一致），静态门禁守住名字来源就够了。

## 本件结论

第 105 件把「发布脚本认哪些名字」守住了，但那份名单当时住在 `release.sh` 里；静默是同一份事实的第二个使用者，它一出现，名单就有了两个潜在的抄写点。所以这一件做的是**把名单搬出脚本**，再把「两个读者都得读它、读了都得在入口上校验」变成判据——这也正是这条主线的形状：事实只能有一处，别处只能是读者。
