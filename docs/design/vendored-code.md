# 仓库里躺着 49 个别人的文件，包名还是我们的

`examples/redisson/` 下有 49 个 `.java`，一个 `pom.xml` 都没有。它们跟 `37cb30c`（升级
Spring Cloud 2025.1.5 / Spring Boot 4 那次）一起进来的，之后再没动过。

## 1. 它们是谁的

每个文件都以这一段开头：

```
/**
 * Copyright (c) 2016-2019 Nikita Koksharov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * ...
 */
```

这是 Redisson 官方 `examples/` 目录的拷贝，作者是 Redisson 的作者本人。文件第二段却是：

```java
package com.spring.cloud.common.redis.redisson.example.locks;
```

**版权是别人的，包名是本项目的**。Apache-2.0 允许这么用，但必须保留版权声明；而一旦包名改成本项目前缀，下一个读代码的人就再也看不出这是第三方示例了。

这几件事加起来只有一种解释：当年想「把 Redisson 的用法留一份参考」，拷进来、改包名、打算以后接进 `extensions/athena-component-redis`，然后没有以后。

## 2. 从来没有编译过

`examples/pom.xml` 的 `<modules>` 只有四个：`athena-micro-service1/2/3`、`athena-ddd-service`。`redisson` 不在里面，也没有自己的 `pom.xml`——所以 `-Pexamples` 构建也碰不到它，`check_reactor_coverage.py` 也发现不了（它只看有 pom 的模块）。

拿 redisson 4.8.0（`athena-bom` 里锁的版本）+ Spring Boot 4.0.10 的 BOM 单独编一次（临时目录，不进仓库）：

```
47 个文件能编过，2 个编不过，44 条错误
```

| 文件 | 错误数 | 原因 |
| --- | --- | --- |
| `objects/GeoExamples.java` | 24 | 写的是 `import org.redisson.api.*;`，靠通配拿 `GeoEntry`；4.8.0 里它在 `org.redisson.api.geo.GeoEntry` |
| `collections/StreamExamples.java` | 20 | 写的是 `import org.redisson.api.StreamMessageId;`；4.8.0 里它在 `org.redisson.api.stream.StreamMessageId` |

两个类都还在，只是**挪了子包**。这比「API 删了」更难发现：报错是「找不到符号」，通配 import 的那个连 import 行都不提示，得自己去翻包结构。

47 个「能编过」也不代表它对——它们只是恰好没碰到挪过位置的类。一份从来没跑过、也没编译过的示例，不能作为「本项目怎么用 Redisson」的参考。

## 3. 处置：删掉，并让门禁拦住下一次

删了 49 个文件（`git rm -r examples/redisson`）。要取回：

```bash
git log --oneline -- examples/redisson | head -1     # 37cb30c
git show 37cb30c^:examples/redisson/example/locks/LockExamples.java
```

真要参考 Redisson 的用法，去官方仓库 `<https://github.com/redisson/redisson/tree/master/redisson/src/test/java/org/redisson/example>` 看**跟当前版本对齐**的那份；要看本项目的用法，看 `extensions/athena-component-redis` 的 `RedisService` 与它的 4 条测试。

新增 `scripts/check_vendored_code.py`（`--root` / `--selftest`）：

| # | 判据 | 为什么 |
| --- | --- | --- |
| 1 | `**/*.java`、`**/*.kt` 前 40 行的**注释里**出现 `Copyright` / `SPDX-FileCopyrightText` / `Licensed under the Apache License` → 报错 | 本仓库自己的 `.java` 没有 license header 惯例（`OrderServiceImpl` 第一行就是 `package`），所以**任何版权声明都是外来的**——这条判据零白名单 |
| 2 | 豁免写 `vendored-code-ok: 原因`，**必须带原因**，且是**文件级** | 确实要内嵌一段带版权头的代码（金样本、比对数据）时留口子；一份版权头里往往既有 `Copyright` 又有 `Licensed under`，逐行豁免会漏掉第二句 |
| 3 | 只在**注释行**查 | 正文里出现 `Copyright` 的常量、字符串、断言数据不误报 |

## 4. 实测

- 删之前：`[vendored] 622 个源码文件`，`FAILED` 49 条，全在 `examples/redisson/`；
- 删之后：`[vendored] 573 个源码文件`，`OK`；
- `--selftest` 八种情形：干净 / 第三方版权头 / 有豁免 / SPDX 头 / 正文提到 / Apache 许可头 / `target` 不扫 / kotlin 也查。

反向验证四条，各改一处跑完还原：

1. `git checkout HEAD -- examples/redisson/example/locks/LockExamples.java`（放回一个）→ `rc=1`，1 条；
2. 在它上面加 `// vendored-code-ok: 反向验证` → `rc=0`；
3. 把豁免改成 `vendored-code-ok:`（不带原因）→ `rc=1`，报第 3 行；
4. `rm -rf examples/redisson` → `rc=0`。

第 3 条是刻意设计的：不带原因的豁免等于没有豁免，否则谁都能一句 `vendored-code-ok` 把外来代码放进来。

## 5. 明确不做

- **不补 `pom.xml` 把它编进 `-Pexamples`**：那等于承认这 49 个文件是本项目的代码。要编得先改包路径、改通配 import，改完还是一份第三方示例——不如不留。
- **不改成「不编译的参考目录」再留一份**：`examples/` 这个名字已经承诺「这些是能跑的示例」；放一份跑不起来的第三方代码进去，比删掉更误导。
- **不在门禁里查「文件是否属于某个 reactor」**：`check_reactor_coverage.py` 管的是「有测试的模块必须在默认 reactor」，没有 pom 的目录它本来就看不见；两者判的不是一件事，不合并。
- **不查 `docs/` 里的代码片段**：文档里引用别人的示例代码（含版权头）是正当引用，判据只落在编译单元上。
