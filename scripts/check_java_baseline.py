#!/usr/bin/env python3
"""Java 基线检查：编译目标、CI 的 JDK、运行时镜像里的 JRE，三处必须对得上。

本仓把「用哪个 Java」这件事记在三处：

- `pom.xml` 的 `<java.version>`——决定 class 文件的 major 版本（25 → 69）；
- `.github/workflows/maven.yml` 的 `setup-java java-version`——决定谁去编译；
- `Dockerfile` 的 `FROM eclipse-temurin:<major>-jre`——决定线上拿什么跑。

三处不一致的时候，只有两个方向会炸，而且都炸在「构建已通过」之后：

- **镜像的 JRE 比编译基线低**：`mvn install` 全绿、镜像 `docker build` 全绿（构建阶段只是
  `COPY` 与 `extract`，`extract` 用的还是同一个低版本 `java`，它读 class 文件时就崩……）——
  实测：JDK 25 编出来的 `athena-gateway-execute.jar`（class file version 69.0）丢进
  `eclipse-temurin:21-jre` 里跑，第一行就是
  `UnsupportedClassVersionError: ... class file version 69.0, this version of the Java Runtime
  only recognizes class file versions up to 65.0`。容器起来即死，CI 里没人 run 过它。
- **CI 的 JDK 比编译基线低**：`maven-compiler-plugin` 的 `release 25` 在 JDK 21 上直接报
  `release version 25 not supported`，这个方向 CI 会红，不用门禁兜——但仍然算「三处不一致」。

反方向（镜像或 CI 的 JDK 比编译基线**高**）不报：target 25 的产物在 JDK 26 上跑是合规的，
把这判成错只会逼人无意义地同步升级。

判据：

1. **硬**：`pom.xml` 必须有 `<java.version>`，没有就无从对账。
2. **硬**：`.github/workflows/*.yml` 里每个 `java-version: <major>` 都不得低于编译基线。
3. **硬**：仓库里每个 `Dockerfile*`（排除 `docs/` 下的示例与 `target/`）的**最后一个**
   `FROM <jdk 镜像>`（即运行阶段）的 major 不得低于编译基线。

明确不做：

- **不校验 `docs/Docker/` 下的示例 Dockerfile**：那是给读者看的教程片段（还停在 17），
  与线上构建无关，纳管只会天天红。
- **不校验 `maven:3.9-eclipse-temurin-25` 这类构建镜像**：它们只在本机/文档里出现，不进构建链。
- **不要求三处严格相等**：只拦「低」，因为只有「低」会让 class 文件读不了。
- **不逐个 stage 判**：多阶段构建的 builder 阶段只做 `COPY` 与 `jarmode=tools extract`（解压
  jar，不加载应用类），拿低版本 JRE 也不会崩；只判最后一个 FROM。
- **不看 `.idea/misc.xml`**：IDE 的 languageLevel 是个人配置，不进构建。

用法：
    python3 scripts/check_java_baseline.py --root .
    python3 scripts/check_java_baseline.py --root . --selftest   # 自测：故意改坏必须报错
"""

import argparse
import glob
import os
import re
import shutil
import sys
import tempfile

# 认得出来的 JDK 基础镜像（repo 的末段）。不在这里的（如 maven:、alpine:）一律跳过。
JDK_IMAGES = {
    "eclipse-temurin",
    "openjdk",
    "amazoncorretto",
    "zulu",
    "ibm-semeru-runtimes",
    "liberica-openjdk-debian",
    "liberica-openjdk-alpine",
}

SKIP_PARTS = ("/target/", "/docs/", "/.git/", "/node_modules/", "/.idea/")

POM_JAVA = re.compile(r"<java\.version>\s*(\d+)\s*</java\.version>")
CI_JAVA = re.compile(r"^\s*java-version:\s*['\"]?(\d+)")


def rel(path, root):
    return os.path.relpath(path, root).replace(os.sep, "/")


def compile_baseline(root):
    pom = os.path.join(root, "pom.xml")
    if not os.path.exists(pom):
        return None, "仓库根上没有 pom.xml"
    with open(pom, encoding="utf-8") as handle:
        text = handle.read()
    match = POM_JAVA.search(text)
    if not match:
        return None, "pom.xml 的 <properties> 里没有 <java.version>，编译基线靠父 pom 默认值，无从对账"
    return int(match.group(1)), None


def ci_baselines(root):
    found = []
    for path in sorted(glob.glob(os.path.join(root, ".github", "workflows", "*.y*ml"))):
        with open(path, encoding="utf-8") as handle:
            for number, line in enumerate(handle, 1):
                match = CI_JAVA.match(line)
                if match:
                    found.append((f"{rel(path, root)}:{number}", int(match.group(1))))
    return found


def dockerfiles(root):
    found = []
    for path in glob.glob(os.path.join(root, "**", "Dockerfile*"), recursive=True):
        normalized = path.replace(os.sep, "/")
        if any(part in normalized for part in SKIP_PARTS):
            continue
        if not os.path.isfile(path):
            continue
        found.append(path)
    return sorted(found)


def java_major_of(image):
    """`eclipse-temurin:25-jre` → 25；`eclipse-temurin:25.0.1_8-jre` → 25；不认识 → None。"""
    name = image.split("@", 1)[0]
    if ":" not in name:
        return None
    repo, tag = name.rsplit(":", 1)
    base = repo.rsplit("/", 1)[-1]
    if base not in JDK_IMAGES:
        return None
    match = re.match(r"(\d+)", tag)
    return int(match.group(1)) if match else None


def stages(path):
    """返回 [(行号, 镜像)]，跳过 `FROM --platform=... ` 的前缀与 `AS name` 的后缀。"""
    found = []
    with open(path, encoding="utf-8") as handle:
        for number, line in enumerate(handle, 1):
            stripped = line.strip()
            if not stripped.upper().startswith("FROM "):
                continue
            image = None
            for token in stripped.split()[1:]:
                if token.startswith("--"):
                    continue
                if token.upper() == "AS":
                    break
                image = token
                break
            if not image or image.startswith("$"):
                continue
            found.append((number, image))
    return found


def run(root):
    problems = []
    baseline, why = compile_baseline(root)
    images = []
    for path in dockerfiles(root):
        # 多阶段构建只看最后一个 FROM：前面的 builder 阶段只做 COPY 与 `jarmode=tools extract`
        # （解压 jar，不加载应用类），拿低版本 JRE 也不会崩；真正加载 class 的是运行阶段。
        found = stages(path)
        if not found:
            continue
        number, image = found[-1]
        major = java_major_of(image)
        if major is not None:
            images.append((f"{rel(path, root)}:{number}", image, major))

    if baseline is None:
        problems.append(why)
        print(f"[java-baseline] 编译基线取不到；报出 {len(problems)} 条")
        for problem in problems:
            print(f"FAILED: {problem}")
        return 1

    ci = ci_baselines(root)
    for where, major in ci:
        if major < baseline:
            problems.append(
                f"{where} 用 JDK {major} 编译，而 pom.xml 的编译基线是 {baseline}"
                f"——`maven-compiler-plugin` 的 release {baseline} 在 JDK {major} 上直接报"
                f"「release version {baseline} not supported」，流水线会在编译这一步红"
            )

    for where, image, major in images:
        if major < baseline:
            problems.append(
                f"{where} 的运行时镜像是 {image}（JDK {major}），而 pom.xml 的编译基线是 {baseline}"
                f"——class 文件 major 是 {baseline + 44}.0，JDK {major} 只认到 {major + 44}.0，"
                f"容器启动第一行就是 UnsupportedClassVersionError；而 mvn install 与 docker build"
                f" 都是全绿的，因为 CI 里没人 run 过它"
            )

    ci_text = "、".join(f"{where}={major}" for where, major in ci) or "（没找到）"
    image_text = "、".join(f"{where}={major}" for where, _, major in images) or "（没找到）"
    print(
        f"[java-baseline] 编译基线 {baseline}（pom.xml）、CI 的 JDK {len(ci)} 处（{ci_text}）、"
        f"运行时镜像 {len(images)} 处（{image_text}）；报出 {len(problems)} 条"
    )
    for problem in problems:
        print(f"FAILED: {problem}")
    return 1 if problems else 0


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def pom(java_version=25):
    if java_version is None:
        return "<project><properties><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties></project>\n"
    return (
        "<project><properties>\n"
        f"    <java.version>{java_version}</java.version>\n"
        "</properties></project>\n"
    )


def workflow(version):
    return (
        "jobs:\n"
        "  build:\n"
        "    steps:\n"
        "      - uses: actions/setup-java@v4\n"
        "        with:\n"
        "          distribution: temurin\n"
        f"          java-version: '{version}'\n"
    )


def dockerfile(major, tag_suffix="jre"):
    return (
        f"FROM eclipse-temurin:{major}-{tag_suffix} AS builder\n"
        "RUN true\n"
        f"FROM eclipse-temurin:{major}-{tag_suffix}\n"
        "ENTRYPOINT [\"java\",\"-jar\",\"app.jar\"]\n"
    )


def case(name, files, expect):
    root = tempfile.mkdtemp(prefix="java-baseline-")
    try:
        for relative, text in files.items():
            write(os.path.join(root, relative), text)
        print(f"  -- {name}")
        code = run(root)
        if (1 if code else 0) == expect:
            print(f"     OK（报出 {1 if code else 0}，期望 {expect}）")
            return True
        print(f"     FAILED（报出 {1 if code else 0}，期望 {expect}）")
        return False
    finally:
        shutil.rmtree(root, ignore_errors=True)


def selftest():
    print("[java-baseline] 自测")
    good = {
        "pom.xml": pom(25),
        ".github/workflows/maven.yml": workflow(25),
        "Dockerfile": dockerfile(25),
    }
    ok = True
    ok &= case("三处都是 25", good, 0)
    ok &= case("编译基线升到 26，镜像还停在 25（本件要拦的那个方向）",
               {"pom.xml": pom(26), ".github/workflows/maven.yml": workflow(26),
                "Dockerfile": dockerfile(25)}, 1)
    ok &= case("编译基线升到 26，CI 还停在 25",
               {"pom.xml": pom(26), ".github/workflows/maven.yml": workflow(25),
                "Dockerfile": dockerfile(26)}, 1)
    ok &= case("镜像 tag 带补丁号 25.0.1_8-jre",
               {"pom.xml": pom(25), ".github/workflows/maven.yml": workflow(25),
                "Dockerfile": "FROM eclipse-temurin:25.0.1_8-jre\n"}, 0)
    ok &= case("镜像比编译基线新（26 跑 target 25，合规）",
               {"pom.xml": pom(25), ".github/workflows/maven.yml": workflow(25),
                "Dockerfile": dockerfile(26)}, 0)
    ok &= case("pom.xml 没有 <java.version>",
               {"pom.xml": pom(None), ".github/workflows/maven.yml": workflow(25),
                "Dockerfile": dockerfile(25)}, 1)
    ok &= case("两个服务的 Dockerfile 都停在 21",
               {"pom.xml": pom(25), ".github/workflows/maven.yml": workflow(25),
                "Dockerfile": dockerfile(21), "app/Dockerfile-gateway": dockerfile(21)}, 1)
    ok &= case("docs 下的示例 Dockerfile 停在 17，不纳管",
               {"pom.xml": pom(25), ".github/workflows/maven.yml": workflow(25),
                "Dockerfile": dockerfile(25), "docs/Docker/Dockerfile-eclipse-temurin": dockerfile(17)}, 0)
    print("[java-baseline] 自测通过" if ok else "[java-baseline] 自测失败")
    return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    root = os.path.abspath(args.root)
    if args.selftest:
        sys.exit(selftest())
    sys.exit(run(root))


if __name__ == "__main__":
    main()
