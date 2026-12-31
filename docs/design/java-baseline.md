# 三处写着用哪个 Java，只有一处会让容器起不来

## 三处事实

| 写在哪 | 写的是什么 | 决定什么 |
| --- | --- | --- |
| `pom.xml` 的 `<java.version>25</java.version>` | 编译目标 | class 文件的 major 版本（25 → 69） |
| `.github/workflows/maven.yml` 的 `java-version: '25'` | 谁来编译 | 流水线的编译器 |
| `Dockerfile` 的 `FROM eclipse-temurin:25-jre` | 线上拿什么跑 | 运行时能认到哪个 major |

三处各自都对，但**没有任何东西保证它们一起改**。升级 Java 是一件改动极小、影响极大、且只在
「下一次发版」时才验收的事：改了 pom 忘了镜像，没人会发现。

## 只有「低」会炸，而且炸在构建之后

实测，拿 JDK 25 编出来的 `athena-gateway-execute.jar`（`target/classes/.../SpringCloudGatewayApplication.class`
的 major 是 69）丢进 `eclipse-temurin:21-jre` 里跑：

```
Exception in thread "main" java.lang.UnsupportedClassVersionError:
  com/spring/cloud/gateway/SpringCloudGatewayApplication has been compiled by a more recent
  version of the Java Runtime (class file version 69.0), this version of the Java Runtime only
  recognizes class file versions up to 65.0
```

同一时刻，这两件事都是绿的：

- `mvn clean install`——在本机 JDK 25 上编译、测试，全过；
- `docker build`——`Dockerfile` 的构建阶段只做 `COPY` 与 `java -Djarmode=tools extract`（解压
  jar，不加载应用类），低版本 JRE 照样跑得完，镜像构建成功。

CI 里没有一步会把这个镜像 `run` 起来（起 9 个服务需要 nacos/mysql/redis，那是另一件事），
所以从提交到合并到发版，一路绿；直到有人 `kubectl apply` 之后 `CrashLoopBackOff`，
日志第一行才是这句。

反方向不炸：`pom` 是 25、镜像是 26，target 25 的产物在 JDK 26 上完全合规。CI 的 JDK 低于
编译基线则会红（`release version 25 not supported`），不需要门禁兜——但它同样属于「三处不一致」，
顺手一起报。

## 门禁

`scripts/check_java_baseline.py`：

1. 从 `pom.xml` 读 `<java.version>` 作为编译基线；读不到直接报（说明基线靠父 pom 默认值，
   对不了账）。
2. 扫 `.github/workflows/*.yml` 的 `java-version:`，低于基线就报。
3. 扫仓库里所有 `Dockerfile*`，取**最后一个** `FROM`（运行阶段）里的 JDK 镜像 major，低于基线
   就报。`eclipse-temurin:25-jre`、`eclipse-temurin:25.0.1_8-jre`、`openjdk:21-slim` 都认；
   认不出 repo 的镜像（`maven:`、`alpine:`）跳过。

读数是
`[java-baseline] 编译基线 25（pom.xml）、CI 的 JDK 1 处（.github/workflows/maven.yml:26=25）、运行时镜像 1 处（Dockerfile:18=25）；报出 0 条`。

自测 8 种：三处都是 25 / 基线升 26 镜像没跟 / 基线升 26 CI 没跟 / 镜像 tag 带补丁号 /
镜像比基线新（合规）/ `pom.xml` 没有 `<java.version>` / 两个 Dockerfile 都停在 21 /
`docs/` 下的示例 Dockerfile 停在 17（不纳管）。

## 反向验证

- 把 `Dockerfile` 运行阶段改成 `eclipse-temurin:21-jre` → 报 1 条，点名 `Dockerfile:18`；
- 把 `pom.xml` 改成 26（CI 与镜像仍是 25）→ 报 2 条，CI 与镜像各一条；
- 都改回来 → 0 条。

## 明确不做

- **不校验 `docs/Docker/` 下的示例 Dockerfile**：那些是给读者看的教程片段（还停在
  `17.0.3_7`），与线上构建无关，纳管只会天天红。
- **不校验 `maven:3.9-eclipse-temurin-25` 这类构建镜像**：只在本机复刻环境与文档里出现，不进构建链。
- **不要求三处严格相等**：只拦「低」，因为只有「低」会让 class 文件读不了；镜像比基线新是合规的，
  判成错只会逼人无意义地同步升级。
- **不逐个 stage 判**：builder 阶段不加载应用类，拿低版本 JRE 不会崩；只判最后一个 `FROM`。
- **不看 `.idea/misc.xml`**：IDE 的 `languageLevel` 是个人配置，不进构建。
- **不在 CI 里真跑一个容器**：那要 `docker build` + 依赖注入，代价远大于本条静态对账；实测数据
  记在本文档里，runbook 的手动步骤可以复用。
