# 文档里教人敲的脚本参数，脚本还认不认

## 一句话

`docs/design/release-fast-rollback-hint.md` 写着 `scripts/release.sh` 的 `--selfcheck`，而 `release.sh` 的
`case` 里只有 `--self-check)`。少一个连字符，落进 `*) die_usage "未知参数：$1"`。

## 后果是实的

```text
$ ./scripts/release.sh --selfcheck
未知参数：--selfcheck
用法：./scripts/release.sh --application <名字> [--deploy <deployment>] [--order <地址>] [--dry-run]（详见 --help）
$ echo $?
2
```

**一个剧本都没跑，退出码 2。** 换成正字 `--self-check`：

```text
$ ./scripts/release.sh --self-check --dry-run
== 自检 1/35：全绿（start → restart → status → smoke → upload → stop）
   [ok] 全绿退出码
   [ok] 连续发布不写版本跨度（没有噪音）
...
$ echo $?
0
```

35 个剧本，全绿退出码 0。差别不是「少跑了三个剧本」，是「一个都没跑」。

这类错在两边都不会响：文档是散文，脚本是一段 `case` 分支，中间没有编译器、没有测试。`shellcheck`
也管不了——它只看脚本自己的语法，不看有没有哪份 Markdown 在教你敲一个它不认的参数。

最坏的后果不是报错，是**报错之后被当成「脚本坏了」**：想验证发布脚本的人敲完文档里那行，看到
「未知参数」，最省事的结论是不验证了。

## 判据

1. **硬**：文档里引用的 `scripts/<名字>.sh` / `scripts/<名字>.py` 必须真实存在。
2. **硬**：跟在脚本名后面的每个 `-x` / `--xxx`，必须在该脚本声明的参数里。`.sh` 从 `case` 分支读
   （`-m|--module)` 这种组合按 `|` 拆开）；`.py` 从 `add_argument` 读，`-h` / `--help` 按 argparse
   的默认行为放行。
3. **硬**：命令行里 `#` 之后是注释，不当作参数——`scripts/verify.sh -m x  # 自动带 -am 一并构建`
   里的 `-am` 是文字，不是 flag；行尾 `\` 续行要先拼起来再解析（`release.sh` 的长命令都分几行写）。
4. **硬**：同一个脚本在多个文档里被引用时，逐个出处报，不合并。

## 修

- `docs/design/release-fast-rollback-hint.md`：`--selfcheck` → `--self-check`。
- `scripts/check_script_flags.py`：四条判据 + `--selftest`。
- `scripts/verify.sh`、`.github/workflows/maven.yml`：接线，与其它 `check_*.py` 同序。

读数格式：

```text
[script-flags] 脚本 50 个、文档 249 份、带参数的引用 170 处、参数 34 种、不一致 0 条
```

改之前是 `不一致 1 条`：

```text
FAILED docs/design/release-fast-rollback-hint.md：scripts/release.sh 不认 --selfcheck；支持的是 --self-check
```

`支持的是 …` 这句按前缀找近似项，正是为了让「少一个连字符」和「写了个完全不同的参数」一眼分得开。

## 反向验证

| 改法 | 期望 | 实测 |
| --- | --- | --- |
| 文档 `--self-check` → `--selfcheck`（改回原样） | 1 条，点名文件与参数 | 1 条 |
| 删掉 `release.sh` 的 `--dry-run) DRY_RUN=1; shift ;;` 分支 | 1 条（文档里 `--dry-run` 只有一处） | 1 条，`docs/design/release-rollback.md` |

两次都还原后再跑一遍，回到 `不一致 0 条`。

自测 7 种（fixture 临时目录，含一个 `.sh` 与一个 `.py`）：

1. 文档与脚本一致 → 0 条。
2. 参数名少个连字符（`--fastt`）→ 1 条。
3. 脚本删掉 `-f|--fast)` 分支，文档还在教 → 3 条（三处出处各报一条）。
4. `.py` 脚本没声明 `--root` → 1 条。
5. 文档引用一个不存在的脚本 → 1 条。
6. 注释里的 `--commented` 不算 → 0 条。
7. 没有文档 → 跳过。

## 明确不做

- **不判反向**（脚本声明了参数、文档没提）：`--skip-silence`、`--force` 这类是给特殊情况留的口子，
  不提是正常的。
- **不判参数值对不对**（`--for 30m` 的 `30m` 是不是合法时长）：脚本自己会校验，`silence.sh` 有
  `MAX_SECONDS` 上限。
- **不判位置参数**（`drill.sh alert-notify`、`silence.sh stop`）：那是子命令不是 flag，要判就得给
  每个脚本写一份子命令表，收益不抵维护成本。
- **不判 `verify.sh` 透传给 mvn 的参数值**（`-m athena-stock-service` 的模块名存不存在）：
  `[reactor]` 管模块清单，这里只判 `-m` 这个 flag 认不认。

## 本件结论

第 100 件，是一条真问题，不是补门禁。改的是一个连字符，抓它的是一层新门禁：50 个脚本、248 份文档、
167 处带参数的引用，从今往后少一个连字符 CI 就红。
