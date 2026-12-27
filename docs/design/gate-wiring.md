# 门禁接线对账：写出来的门禁，两个入口都得真的调用它

## 1. 为什么做

`scripts/` 下有 20 个 `check_*.py`。它们的作用全在「有没有人跑到它」——脚本写对写错，
只要没人调用，和没写过是一样的，而报错的地方还多了一层：**CI 全绿**。

调用门禁的地方有两处，各自演化：

- 本地 `scripts/verify.sh`：改动者推之前跑的，`check_k8s` / `check_runbook` / `check_scripts` /
  `check_monitoring` 几段合计调用了全部 19 个；
- CI `.github/workflows/maven.yml`：唯一会在干净机器上重跑的地方，只调用了 15 个。

差出来的 4 个是：

| 脚本 | 查什么 | 为什么它特别该在 CI 跑 |
| --- | --- | --- |
| `check_doc_numbers.py` | 文档里写死的计数（告警条数、端点个数、curl 示例数、规则文件数） | 改代码就会变，而改代码的人不会同时想起文档 |
| `check_metrics_consistency.py` | 指标名在 Java、看板 JSON、告警规则三处一致 | 看板和规则是静态文件，只有对着干净仓库才看得出漏了哪一处 |
| `check_release_params.py` | 发布脚本收了位置参数却没用它 | `bash -n` 通过、跑起来也不报错，第 118 件那个 bug 就是这么混进去的 |
| `check_release_reads.py` | 发布读口是否该按环境筛 | 光看代码分不出「这里漏了环境」和「这里有意不筛」 |

这四件检查的东西全是「本地改完看不出来」的一类，却偏偏是本地独占。**「CI 全绿」对它们
没有任何保证力**——这正是这一族问题的要害：不是某一条检查写错了，而是「谁在跑它」这件事
本身没人对账。反过来也一样，新增一个门禁时，人容易只接自己习惯的那一处。

## 2. 在哪跑

`scripts/check_gate_wiring.py`，被 `scripts/verify.sh` 的 `check_scripts()` 段末尾调用，
`maven.yml` 里是 `Check gate wiring` 一步（放在所有门禁步骤之后，它要读到整份文件）：

```bash
python3 scripts/check_gate_wiring.py --root .            # 对账
python3 scripts/check_gate_wiring.py --root . --selftest # 自测：少接一处必须红
```

输出形如：

```
[gate-wiring] 门禁脚本 20 个：scripts/verify.sh 调用 20 个、.github/workflows/maven.yml 调用 20 个、scripts/ci-skip.txt 登记 0 条
[gate-wiring] OK
```

## 3. 四条判据

1. **每个 `check_*.py` 必须在 `verify.sh` 里被调用**。本地入口漏接，等于改动者自己永远不会
   跑到它——那就只剩 CI 这一次机会，而 CI 红要一轮推送才能看见。
2. **每个 `check_*.py` 必须在 `maven.yml` 里被调用**，除非登记在 `scripts/ci-skip.txt` 里并写明
   「为什么 CI 上做不到」。判据问的不是「有没有登记」，而是「能不能在干净机器上跑」：
   要起 docker、要连真实集群、要几十分钟的才登记，其余一律接。
3. **两处出现的 `scripts/check_*.py` 名字必须真实存在**。脚本改名或删掉之后，残留的引用会
   让门禁在 CI 上以「找不到文件」为由红一次，然后被人误当成脚本坏了删掉这一步——引用和文件
   必须双向对得上。
4. **`ci-skip.txt` 双向校验**：登记的要真实存在、要真的没在 CI 跑（后来接上了就报
   「豁免过期」）、每行必须给理由（只写脚本名等于没表态）、不许重复登记。

## 4. 实现要点

- **只认 `scripts/` 下的 `check_*.py`**：`build-images.sh`、`drill.sh`、`smoke.sh`、`release.sh`
  这些是工具不是门禁，它们的调用点各自不同（`drill.sh` 只在演练时手动跑），不对账。
- **按行内 `#` 之后剥掉再匹配**：`verify.sh` 的说明文字里、`maven.yml` 的注释里都提到过脚本名，
  不剥的话「注释里提到」会被当成「已经调用」。自测里专门有一条「注释里提到不算调用」。
- **`ci-skip.txt` 现在是空的**（只有头注释）：这一次把差的 4 个全接进了 CI，它们都是纯静态、
  零依赖、跑完不到 1 秒。空清单同样要过双向校验——以后真需要登记时格式已经定好。
- **`--selftest` 十一种**：一致 / 本地漏接 / CI 漏接 / CI 漏接但登记了 / 登记了又接进 CI /
  登记没写理由 / 登记了不存在的脚本 / 本地引用拼错 / CI 引用拼错 / 注释里提到不算调用 /
  一个门禁都没有。最后一条是防「判据空转」：`scripts/` 下一个 `check_*.py` 都没有时，
  这条检查不能安安静静地 OK。
- **门禁自己也在判据范围内**：`check_gate_wiring.py` 一样要出现在两个入口，否则它守别人的时候
  自己成了例外。

## 5. 不做

- **不比对两个入口的调用顺序**：`verify.sh` 按 k8s / runbook / scripts / monitoring 分组，
  CI 按从静态到重的顺序排；顺序是编排细节，不影响「有没有跑到」。
- **不检查「有没有带 `--selftest`」**：CI 上只跑对账、本地跑对账加自测，是有意的取舍——
  自测是写门禁时的事，CI 上再跑一遍只是重复。
- **不把 `verify.sh` 的其他段（heredoc 里的 k8s 结构校验、`kubectl` dry-run）也纳入对账**：
  它们不是独立脚本，没法按文件名对齐到 CI 步骤。
- **不检查 `maven.yml` 里步骤名与脚本名的对应关系**：步骤名是人读的标签，改它不该红。
- **不自动补接线**：漏接时要人决定「接进去」还是「登记豁免」，脚本只负责让这件事不能悄悄过去。

## 6. 验收

- 正常仓库：`[gate-wiring] 门禁脚本 20 个：scripts/verify.sh 调用 20 个、.github/workflows/maven.yml 调用 20 个、scripts/ci-skip.txt 登记 0 条` + `[gate-wiring] OK`。
- 反向实测三条（都是改坏再复原）：
  1. 从 `maven.yml` 删掉 `Check doc numbers` 一步 → `[gate-wiring] FAILED .github/workflows/maven.yml: check_doc_numbers.py 没被调用，也没登记在 scripts/ci-skip.txt——CI 上这一条从来没查过`，退出 1；
  2. 往 `ci-skip.txt` 登记已经在 CI 跑的 `check_doc_links.py` → `[gate-wiring] FAILED scripts/ci-skip.txt: check_doc_links.py 已经接进 CI，登记过期——删掉这一行`，退出 1；
  3. 把 `verify.sh` 里 `check_gate_wiring.py` 的两行注掉 → `[gate-wiring] FAILED scripts/verify.sh: check_gate_wiring.py 没被调用——写在 scripts/ 里，本地谁也不会跑到它`，退出 1。
- 干净副本实测：`git clone --depth 1` 出来、把改动复制进去（没有 `target/`，与 CI 一致），
  五个脚本（新门禁 + 补上 CI 的 4 个）全部 `rc=0`。
- `--selftest` 十一种全过。