# 手册让你敲的那个端口，服务没在听

`docs/runbook.md` 里三段处置步骤的第一句都是「第一眼看」：

> `curl -s 'http://127.0.0.1:8020/order/reconciler'`

而 `order-service` 的 `server.port` 是 **8011**。**8020 在整个仓库里只出现在这三行手册里**——
它不属于任何服务、任何 compose 配置、任何清单。值班照着敲，拿到 `Connection refused`，
接下来他会怀疑是服务挂了，去翻日志、去重启 Pod，而真正的问题是手册里那个数字是编的。

为什么两道门禁都没抓到：

* `[runbook]` 的判据是「端点存在」「每个自定义端点有 curl 示例」「POST 带 Content-Type」——
  它看的是 `/actuator/xxx` 这个**端点**，不看 `IP:port`；而且 `/order/reconciler` 是业务
  Controller 的路径，连 `/actuator/` 这个前缀都没有，压根不在它的视野里；
* `[k8s-ports]` 比的是清单 `containerPort` 与模块 `server.port`——手册不属于清单。

于是「服务端口」这份事实在**第四处**被抄了一遍（`server.port`、清单 `containerPort`、
`prometheus.yml` 的 target、手册的地址），前两处有人对账，后两处没有。

## 判据

`scripts/check_runbook_addresses.py`：

1. 扫 `docs/runbook.md`，抽 `127.0.0.1:P` / `localhost:P`（`${PORT}` 这类占位不匹配，天然跳过）。
2. P 必须是某个模块 `src/main/resources/application.yml` 里的 `server.port`，或是监控栈的端口
   （prometheus 9090 / alertmanager 9093 / grafana 3000，从 `deploy/monitoring/docker-compose.yml` 读）。
3. URL 路径首段能唯一对上某个服务时，P 还得是**那个**服务的：`/stock/…` 配 8031，
   配成 8011 也是错的——端口合法但服务不对，同样连不上或连到别人的接口。
4. `docs/Seata/application.yml` 这类讲解用示例不算服务端口（`docs/` 目录排除）。

命令：

```bash
python3 scripts/check_runbook_addresses.py --root .
python3 scripts/check_runbook_addresses.py --root . --selftest
```

当前读数：`[runbook-addr] 手册地址 13 处、服务端口 9 个 + 监控栈 3 个、报出 0 条`。

## 一个顺带暴露的 bug

第一版 `service_name()` 写的是 `module[6:]`——`athena-` 是 **7** 个字符，少切一位，于是
`athena-order-service` 变成 `-order-service`、去掉后缀成了 `-order`，映射表里没有一个 key 叫
`order`，判据 3 静默失效（自测「端口合法但服务不对」那一例期望 1 条、实际 0 条，被自测逮住）。

同一个错在上一件（用例数对账）的 `check_test_cases.py` 里也有一份，但那里用「模块名以文档短名
结尾」的宽松匹配：`-order` 也 endswith `order`，于是**这个 bug 在那边被宽松匹配掩盖了**。
两处一起改成 `len("athena-")`。记这一笔是因为它说明了一件事：宽松匹配能减少假红，也会吃掉
真 bug——同一份字符串处理写两遍时，严格的那份反而更容易把问题暴露出来。

## 落地

* 修 `docs/runbook.md` 三处 `8020` → `8011`（`/order/reconciler` 的路径本身是对的，只是端口编错）。
* 接线：`verify.sh` 的 `check_scripts` 段（`check_test_cases` 之后——同属「文档与产物对账」）；
  `maven.yml` 的 `Check runbook addresses`（放在 `Check test class names` 之后，静态检查不需要构建）。
* `[gate-wiring]` 30 → **31**、`[gate-docs]` 31/31。
* 自测 6 种：端口与服务一致 / 端口不属于任何服务 / 端口合法但服务不对 / 监控栈端口放行 /
  占位端口不算地址 / 没有 runbook 时跳过。

## 验收

1. 修前：`[runbook-addr] 手册地址 13 处、服务端口 9 个 + 监控栈 3 个、报出 3 条`，
   三条都指到 `docs/runbook.md` 的第 245 / 256 / 271 行。
2. 反向两条精确变红：① 把一处改回 `8020` → 「第 245 行写着 :8020，但没有任何服务的 server.port
   是这个值」；② 把 `/stock/reconciler` 的 `8031` 换成 `8011` → 「第 193 行是 /stock 的地址
   却用了 8011，stock 听在 8031」。
3. 修后 `OK`；`[docs]` 9 处数字不受影响（curl 43 条未变）。

## 不做

* **不校验主机名**：k8s 场景写的是 `athena-alert:8085`（Service 名），不是 IP；主机名与 Service 的
  对应已由 `[k8s-endpoints]` 管着，两件事不要混成一条。
* **不校验路径本身**：`/order/reconciler` 是不是真有这个 `@GetMapping`，属于代码与文档的对账，
  成本高、且业务端点改名远比端口改名少见；这一件只保证「敲下去能连上」。
* **不扫 `docs/` 下其它 md**：设计文档里大量「假设它跑在 8080」的讲解句，全扫会把假红堆成噪音。
  手册是唯一一份「让人照着敲」的文档，先守它。
* **不把端口写进配置再引用**：手册要能直接复制粘贴，`http://127.0.0.1:${PORT}/…` 那种占位符
  得先赋值才能用，值班最不想做的事就是查变量。
