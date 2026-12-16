# 发布版本留痕：把这版上的是哪个镜像记下来

排障第一问永远是「这个服务现在跑的是哪个 tag」。现在的答案是：登上去 `kubectl describe`，或者翻 CI 日志。
发布记录表里只有「谁、什么时候、过没过、发布单在哪」，没有「上的哪一版」。

回滚时这个洞更明显：`--rolled-back-to` 要人手抄一个 revision 号，抄错就是把别的版本撤回去。

这一件把镜像 tag 与 revision 记进发布记录：发布单里能看见，库里能查到，`GET /release/last`、
`/release/history` 能回显。

## 1. 为什么只记两个字段

- **镜像 tag**（`containers[0].image` 原样）：回答「跑的是什么」。带 registry 与 digest 的长串也照存，
  不做「拆成仓库/标签」的解析——解析规则一多，遇到 `@sha256:` 或私有 registry 就出错，而人看的是整串。
- **revision**（`metadata.annotations["deployment.kubernetes.io/revision"]`）：回答「第几次改的」，
  也是 `--rolled-back-to` 最自然的取值。

不记 Pod 名、不记 ReplicaSet 哈希、不记节点：这些是一次性的，记下来只会让表变宽、让人误以为有意义。

## 2. 接口变化

两个 POST 各多认两个**可选**参数，不传就是 `null`（老调用方、手敲 curl 不受影响）：

```bash
curl -X POST 'http://127.0.0.1:8085/release/report?application=order-service&image=registry%2Fathena%2Forder%3A1.4.0&revision=42&ticketPath=logs%2Frelease-order-service.md' \
  -H 'Content-Type: application/json' --data-binary @logs/release-order-service-20261215T080000Z.json

curl -X POST 'http://127.0.0.1:8085/release/rollback?application=order-service&rolledBackTo=41&image=registry%2Fathena%2Forder%3A1.3.9&revision=43'
```

- `image` 最长 512 字符（`registry/repo:tag@sha256:…` 确实能这么长），`revision` 最长 64。
- 两者都拒控制字符（换行、制表符）：URL 参数里出现换行只可能是拼错或注入。
- 超长 / 含控制字符 → `Result.code="400"`，HTTP 仍 200，和现有六类拒绝同一个口径。
- 回滚的 `revision` 记的是**回滚后**的 revision，`rolledBackTo` 仍单独存在 `report_json` 里：
  一个回答「现在是第几次」，一个回答「撤回到了哪个版本」，不能混。

`GET /release/last` 与 `/release/history` 的 `data` 各多两个字段 `imageTag`、`revision`；
`/release/stats` 的形状不变（它是计数，不是版本台账），后来只加了「同镜像重启次数」，见
[同镜像重启计数](release-stats-reboots.md)。

## 3. 表结构

`release_record` 加两列（`docs/sql/alert.sql` 同步 Create 语句），存量库手工执行：

```sql
ALTER TABLE release_record
  ADD COLUMN image_tag VARCHAR(512) NULL COMMENT '发布出去/回滚后实际运行的镜像（containers[0].image 原样）' AFTER ticket_path,
  ADD COLUMN revision  VARCHAR(64)  NULL COMMENT 'deployment revision（回滚记录里是回滚后的）' AFTER image_tag;
```

不加索引：没人按镜像查，只按它展示。

## 4. 脚本侧

`release.sh` 在滚动成功之后读一次（回滚在 `rollout undo` + 就绪之后读一次）：

```bash
kubectl -n <ns> get deployment/<deploy> -o jsonpath='{.spec.template.spec.containers[0].image}'
kubectl -n <ns> get deployment/<deploy> -o jsonpath='{.metadata.annotations.deployment\.kubernetes\.io/revision}'
```

- 读不到（没权限 / deployment 刚被删）只是留空，不阻断发布：这一项是存档，不是门禁。
- 值原样进发布单的一行「版本」：`registry/athena/order:1.4.0（revision 42）`，读不到就写「未知」。
- 上报时拼成 `&image=<URL 编码>&revision=<URL 编码>`，空值不拼。
- 滚动**前**还会再读一次，用来判断「这次到底换没换版本」（`rollout restart` 不改镜像），
  见 [发布前后版本对比](release-version-diff.md)。
- `--dry-run` 不读集群，只打印将要执行的 `kubectl get`。

## 5. 验收

- 单测（`ReleaseReportServiceTest`）：`image`/`revision` 缺省为 `null`；超长 400；含换行 400；合法值原样进 `ReleaseRecordWrite`；
  回滚路径同样四条。
- 集成测试（`ReleaseReportIntegrationTest`，真实 MySQL 容器 + 真实 HTTP）：带 `image`/`revision` 推报告 → 库里两列有值、
  `/release/last` 与 `/release/history` 都回显；不带 → 都是 `null`；回滚记录同样。
- 脚本自检（`release.sh --self-check`，70 → **84** 条、九种剧本 → **十种**）：假 kubectl 按 `FAKE_IMAGE`/`FAKE_REVISION` 回答，
  断言上传 URL 带 `&image=`、`&revision=42`，发布单里有「版本」行；`--dry-run` 只打印两条 `kubectl get`；
  新增第十种剧本 `FAKE_IMAGE="" FAKE_REVISION=""`：读不到也照样发布成功、只 `[warn]`、单子写「未知」、空值不拼参数。
- `verify.sh` 的 `[release]` 段与 `[runbook]` 段（curl 示例计数）跟着更新。