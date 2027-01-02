# 容器属于谁：起的时候没打 label，清的时候只认 label

## 一句话

「哪些容器属于本仓」有两处：`docker run` 时打的 label，和清理时按 label 过滤。Java 侧 Testcontainers 全部 `.withLabel("io.jxf.project", "jxf-cloud")`、`verify.sh` 的 `OWN_TC_LABEL` 也认这个值；但 shell 侧的容器一直是只靠**名字前缀**认的——`drill.sh` 的三个容器与 CI 的 `gateway-ci` 都没有 label。

## 后果是实的

实测（`alpine:3`，跑完立刻删）：两个容器都在跑，

```
$ docker ps --format '{{.Names}}' | grep athena-probe
athena-probe-label
athena-probe-nolabel
$ docker ps -aq --filter "label=io.jxf.project=jxf-cloud" | wc -l
1
$ docker rm -f $(docker ps -aq --filter "label=io.jxf.project=jxf-cloud")
$ docker ps --format '{{.Names}}' | grep athena-probe
athena-probe-nolabel        ← 按本仓口径清理之后它还在
```

换算到实际场景：

1. `drill.sh` 的 `athena-drill-mysql` / `-kafka` / `-alertmanager` 靠 `trap cleanup EXIT` + `docker rm -f "$NAME"` 收尾。演练被 `kill -9`、机器重启、或者换个人接手时（他不知道上一轮起过什么名字），按本仓口径 `docker ps -aq --filter label=io.jxf.project=jxf-cloud` 看不见它们；它们继续占着 18401 / 19092 / 19094，下一轮演练起不来，还得人手工 `docker ps -a` 一个个认。
2. CI 的 `gateway-ci` 同样没 label，步骤内靠 `docker rm -f gateway-ci` 删。跑挂了留一个同名容器，下一次靠开头的「先删同名」兜住——这是「靠名字」而不是「靠归属」，容器一旦被改名（或换了步骤里起的另一个服务），兜底就失效。

名字前缀本身也不是错，错的是**它成了唯一的凭据**：label 是容器自己带着走的事实，名字是别人记着的事实。

## 判据

`scripts/check_container_labels.py` 四条：

1. **硬**：`scripts/*.sh` 与 `.github/workflows/*.yml` 里每条 `docker run`，没有 `--rm`（会留下容器）的必须带本仓 label。用变量 `--label "$OWN_LABEL"` 的，该脚本必须把 `OWN_LABEL` 声明成本仓那个值（变量为空时 docker 会当成「没有 label」，静默放过）。
2. **硬**：`io.jxf.project=` 出现的每个字面值都必须与 `verify.sh` 的 `OWN_TC_LABEL` 一致。label 值是一份事实，两处抄写就会漂成 `jxf-boot`，那时清理正好漏掉一半。
3. **硬**：`drill.sh` 的 `cleanup()` 必须按 label 过滤过。只按名字删的话，换名字/换人就没有第二次机会。
4. **硬**：workflow 里 `docker run` 起了长驻容器的，收尾处要有按 label 的兜底删除。

`--rm` 的临时容器免检（`verify.sh` 里的 amtool / promtool、`build-images.sh` 的自检容器都属于这一类，它们跑完自己就没了）。

## 修

- `scripts/drill.sh`：`OWN_LABEL="io.jxf.project=jxf-cloud"` + `OWN_ROLE_LABEL="io.jxf.role=drill"`；三个 `docker run` 各加两条 `--label`；`cleanup()` 先按 `label` 收、再按名字兜底。
- `.github/workflows/maven.yml`：`gateway-ci` 加 `--label io.jxf.project=jxf-cloud --label io.jxf.role=ci-smoke`；三处 `docker rm -f gateway-ci`（前置、失败分支、成功收尾）各补一行按 label 的兜底删除。
- `scripts/check_container_labels.py`（新建）：上面四条 + 5 种自测；接进 `scripts/verify.sh` 与 `.github/workflows/maven.yml`。
- 文档：`README.md` 门禁段、`TESTING.md` 基线读数与逐件说明、`docs/design/README.md` 索引。

为什么用 `io.jxf.role` 做第二维：`drill` 与 `ci-smoke` 的清理范围必须分开——按 `io.jxf.project` 一条会把正在跑的 CI 容器也删了。实测：两个名字完全不同的 `athena-drill-orphan-*` 按 `role=drill` 被删掉，同项目的 `gateway-ci`（`role=ci-smoke`）仍在。

## 反向验证

| 动作 | 期望 |
| --- | --- |
| 去掉 `drill.sh` 里 mysql 那条的 `--label` | 1 条「没有本仓 label」 |
| 去掉 `cleanup()` 里的 label 过滤 | 1 条「cleanup() 没有按 label 过滤」 |
| `OWN_LABEL` 改成 `io.jxf.project=jxf-boot` | 1 条「label 值不一致」 |
| 去掉 `gateway-ci` 的 `--label` | 1 条「没有本仓 label」 |
| 恢复后 | 0 条；读数 `扫 8 个文件、11 条 docker run（长驻 4 条）、label 值 1 个` |

## 明确不做

- **不把 `verify.sh` 里那几个 `docker run --rm`（amtool / promtool）也加 label**：它们 `--rm` 自删，加了只是噪音；门禁本来就免检这一类。
- **不用 `org.testcontainers=true` 当本仓标识**：那是机器级作用域，同机别的仓库（jxf-boot / yichen-pay / yichen-mall / yichen-cloud）并行跑的容器会被一起删——2026-12-28 第 73 件收尾就误删过 12 个。
- **不改 `athena-drill-*` 的名字前缀**：名字对人是可读的线索，保留；本件只是让 label 也成为凭据，两者并存。
- **不在 `cleanup()` 里加 `docker system prune`**：那是机器级动作，与「只清自己的」直接冲突。

## 本件结论

[58 个测试容器，只有一个能认出来是谁起的](testcontainers-own-label.md) 给 Java 侧的测试容器打上了本仓 label、把清理收窄成「只认这个 label」；当时漏掉的是另一半——**shell 与 CI 起的容器从来没打 label**，于是「按 label 清理」这个更安全的口径对它们不适用，只能用更粗的名字前缀。这一件把两处对齐：起的时候打同一份 label，清的时候两个凭据都在。
