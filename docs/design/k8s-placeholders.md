# 上线前会漏换的那几个值

`deploy/kubernetes/10-config.yaml` 的 Secret 里有三个占位值：`DB_PASSWORD: change-me`、
`JWT_PRIVATE_KEY: ""`、`JWT_PUBLIC_KEY: ""`。注释写着「上线前必须替换，不要提交真实密码」。

仓库里必须有占位值——不能把真密码提交进来。问题不在占位值本身，在**没人管**：

- `scripts/release.sh` 的「前置」只检查并发发布互斥，**完全不看 Secret 是不是还是占位**。
  带着 `change-me` 上线，发布流程会一路成功；
- 反过来，如果有人把真密码填进 Secret 并提交，同样没人管——而且看起来像「已经替换过了」。

## 1. 为什么不能直接禁止占位值

「清单里不许出现 `change-me`」这条判据是错的：它逼着人要么提交真凭据，要么把占位值写成
`change-me2` 绕过去——后者更糟，因为连规律都没了。

正确的形状是**登记 + 双向校验**：占位值是预期的，但每一项都必须被显式登记过；登记过的项
一旦不再是占位，就说明发生了不该发生的事。

## 2. ConfigMap 与 Secret 不是一回事

| | ConfigMap 里的值 | Secret 里的值 |
| --- | --- | --- |
| 语义 | **直接生效**，写什么 Pod 用什么 | 仓库里通常只是模板，真实值在集群里 |
| 出现占位值 | 错。`DB_PASSWORD: change-me` 写进 ConfigMap 就是拿 `change-me` 当密码 | 预期。必须登记 |

所以判据对两者不同：ConfigMap 里出现占位值直接报错；Secret 里的占位值要求登记。

## 3. 登记表与双向比

`deploy/kubernetes/placeholders.txt`，一行一项 `<namespace>/<Secret 名>/<key>`：

```
athena/athena-secret/DB_PASSWORD
athena/athena-secret/JWT_PRIVATE_KEY
athena/athena-secret/JWT_PUBLIC_KEY
```

`scripts/check_placeholders.py` 拿它双向比：

| # | 判据 | 报法 |
| --- | --- | --- |
| 1 | ConfigMap 的 `data` 里不许出现占位值 | `ConfigMap athena/athena-env: DB_PASSWORD = 'change-me' 是占位值，ConfigMap 直接生效，这里不能留占位（凭据该放 Secret）` |
| 2 | Secret 里判为占位但没登记的项 | `Secret athena/athena-secret: REDIS_PASSWORD = 'change-me' 是占位值但没登记——上线前会漏换` |
| 3 | 登记了的项必须仍在 Secret 里、且仍是占位 | `登记表里的 athena/athena-secret/DB_PASSWORD 现在是 'Prod2026x'，不再是占位值——要么真凭据被提交进了仓库（必须撤掉），要么已经换过而登记表没删` |

第 3 条是这条门禁真正值钱的地方：它把「有人提交了真凭据」变成了一条会红的检查，而不是
靠人 review 时盯着 diff 看。

## 4. 什么算占位值

保守判定，只认明确的写法：

- 全等命中：`change-me` / `changeme` / `changeit` / `change_me` / `password` / `passwd` /
  `secret` / `todo` / `xxx` / `test` / `dummy` / `example` / `placeholder`（大小写不敏感）；
- 形如模板：`<your-password>`、`<...>`（首尾是尖括号）；
- 含片段：`your-` / `your_` / `replace` / `placeholder` / `change-me` / `changeme`；
- 空字符串——**仅当 key 看起来是凭据**（含 `KEY` / `PASSWORD` / `SECRET` / `TOKEN` / `PWD`）。
  `JWT_PRIVATE_KEY: ""` 是占位；一个普通的空配置项不是。

`DB_USERNAME: root` 不算占位（`root` 是真实默认账号，不该换的写法也是它），所以不在登记
表里 —— 它属于「该换但不是占位写法」，见第 6 节。

## 5. 第一版误报了，教训记在这里

第一版把 `<` 与 `>` 直接放进片段表。跑真实仓库立刻红在：

```
ConfigMap athena/athena-point-backfill-sql: backfill.sql = "... WHERE p.count > 0 ..." 是占位值
```

回填 SQL 里的 `p.count > 0` 命中了 `>`。**SQL、证书正文、任何长文本里都有尖括号与 `your-`**，
按片段判会一路误报。

修法两条：

1. 长值（超过 60 字符）不按片段判，只按全等判；
2. `<`/`>` 不再作为片段，改成「首尾都是尖括号」才算模板。

并把这条写进 `--selftest`（第 7 种情形：ConfigMap 里放一段含 `>` 的 SQL，必须不报）——
否则下次改这个函数又会退化。

## 6. 明确不做

- **不改 `scripts/release.sh`**。它 5047 行、带五十二种剧本的自测，加一步要连自测一起
  改，风险和收益不成比例。运行时侧的正确做法是发布前读集群里的 Secret
  （`kubectl -n athena get secret athena-secret -o jsonpath='{.data.DB_PASSWORD}'`）判断
  实际值，那件事该单独一件做。
- **不把 `DB_USERNAME: root` 登记进表**。它不是占位写法，登记进来会与第 3 条判据冲突。
  它属于「该换但门禁管不了」的一类，只能靠发布前人工确认，写在这里备案。
- **不扫描 `docs/` 与 `examples/`**：那里出现的 `change-me` 是说明文字。
- **不校验 Secret 的 `data`（base64）**：解不开语义，只看 `stringData`。

## 7. 实测记录

### 正向

```
$ python3 scripts/check_placeholders.py --root .
[placeholders] 登记表里 3 项占位值，全部仍在 Secret 里且仍是占位
[placeholders] OK      rc=0

$ python3 scripts/check_placeholders.py --selftest
[placeholders] 自测 OK（已登记 / 未登记 / 真值入仓 / ConfigMap 占位 / 登记悬空 / 空串 / 长值不误报 七种都判对）
```

### 反向验证四条（各改一处、跑完还原）

① 把 `DB_PASSWORD: change-me` 换成 `Prod2026x`（模拟真凭据入仓）：

```
[placeholders] FAILED 登记表里的 athena/athena-secret/DB_PASSWORD 现在是 'Prod2026x'，不再是占位值——要么真凭据被提交进了仓库（必须撤掉），要么已经换过而登记表没删
      rc=1
```

② Secret 里新增 `REDIS_PASSWORD: change-me` 但不登记：

```
[placeholders] FAILED Secret athena/athena-secret: REDIS_PASSWORD = 'change-me' 是占位值但没登记——上线前会漏换，请在 deploy/kubernetes/placeholders.txt 里加一行
      rc=1
```

③ ConfigMap 的 `athena-env` 里加 `DB_PASSWORD: change-me`：

```
[placeholders] FAILED ConfigMap athena/athena-env: DB_PASSWORD = 'change-me' 是占位值，ConfigMap 直接生效，这里不能留占位（凭据该放 Secret）
      rc=1
```

④ 登记表里加一行不存在的 `athena/athena-secret/REDIS_PASSWORD`：

```
[placeholders] FAILED 登记表里的 athena/athena-secret/REDIS_PASSWORD 在清单里找不到这个 key
      rc=1
```

还原后回到「3 项 / OK」。

### 全门禁

```
$ ./scripts/verify.sh --k8s-only        rc=0
[k8s-ports] OK   [k8s-wiring] 9 条   [k8s-refs] 22 条   [placeholders] 3 项
[k8s] 解析 23 个对象，其中 Deployment 9 个   [k8s] OK
```