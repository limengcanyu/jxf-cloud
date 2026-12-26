#!/usr/bin/env python3
"""清单里的占位值体检。

仓库里的清单必然带占位值——不能把真密码提交进来。真正的问题是两件事：

1. **占位值出现在 ConfigMap 里**。ConfigMap 的 `data` 是直接生效的，写进去什么 Pod 就
   用什么。`DB_PASSWORD: change-me` 写在 Secret 里是模板，写在 ConfigMap 里就是错的。
2. **占位值没人管**。今天加一个 `REDIS_PASSWORD: change-me`，没人提醒，上线时就漏换。
   反过来更糟：有人把真密码填进了 Secret 并提交——这不但没被发现，还会被当成「已经
   替换过了」。

所以用一张登记表 `deploy/kubernetes/placeholders.txt`：每一个「上线前必须换掉」的项都
写进去，门禁双向比：

- Secret 里判为占位但没登记的项 → 红（漏换的风险没人知道）；
- 登记了的项在 Secret 里不再是占位（或找不到）→ 红（要么真凭据入仓了，要么 key 改名了）。

用法：
    python3 scripts/check_placeholders.py --root .
    python3 scripts/check_placeholders.py --root . --selftest
"""

import argparse
import glob
import os
import sys

import yaml

REGISTRY = os.path.join("deploy", "kubernetes", "placeholders.txt")

# 保守清单：只认这些明确的占位写法，避免把 root / 空值之类正常默认值也判成占位
EXACT = {"change-me", "changeme", "changeit", "change_me", "password", "passwd",
         "secret", "todo", "xxx", "test", "dummy", "example", "placeholder"}
FRAGMENTS = ("your-", "your_", "replace", "placeholder", "change-me", "changeme")
# 长值不按片段判：SQL、证书正文里到处是 `>` 和 `your-` 这类字符，按片段判会一路误报。
# 第一版把 "<" / ">" 放进片段表，结果把回填 SQL 的 `p.count > 0` 判成了占位值。
LONG_VALUE = 60


def credential_sounding(key):
    upper = str(key).upper()
    return any(word in upper for word in ("KEY", "PASSWORD", "SECRET", "TOKEN", "PWD"))


def is_placeholder(key, value):
    """value 是否是一个「上线前必须换掉」的占位值。

    空字符串只在 key 看起来是凭据时才算——`JWT_PRIVATE_KEY: ""` 是占位，一个普通的空
    配置项不是。
    """
    if value is None:
        return False
    text = str(value).strip()
    if text == "":
        return credential_sounding(key)
    lowered = text.lower()
    if lowered in EXACT:
        return True
    if len(text) > LONG_VALUE:
        return False
    if text.startswith("<") and text.endswith(">"):
        return True
    return any(fragment in lowered for fragment in FRAGMENTS)


def load(root_dir):
    """返回 (configmaps, secrets)：{(ns, name): {key: value}}。"""
    configmaps, secrets = {}, {}
    for path in sorted(glob.glob(os.path.join(root_dir, "deploy", "kubernetes", "*.yaml"))):
        with open(path, encoding="utf-8") as handle:
            for doc in yaml.safe_load_all(handle):
                if not doc:
                    continue
                meta = doc.get("metadata") or {}
                key = (meta.get("namespace", "default"), meta.get("name"))
                if doc.get("kind") == "ConfigMap":
                    merged = dict(doc.get("data") or {})
                    merged.update({k: "<binary>" for k in (doc.get("binaryData") or {})})
                    configmaps[key] = merged
                elif doc.get("kind") == "Secret":
                    merged = {}
                    # data 是 base64，没法判语义；stringData 才是可读的
                    for name, value in (doc.get("stringData") or {}).items():
                        merged[name] = value
                    for name in (doc.get("data") or {}):
                        merged.setdefault(name, "<base64>")
                    secrets[key] = merged
    return configmaps, secrets


def read_registry(root_dir):
    """返回 ([(ns, name, key)], 错误)。一行一项，格式 athena/athena-secret/DB_PASSWORD。"""
    path = os.path.join(root_dir, REGISTRY)
    if not os.path.exists(path):
        return None, ["登记表 {} 不存在（每一项上线前必须换掉的占位值都要登记）".format(REGISTRY)]
    entries, errors = [], []
    with open(path, encoding="utf-8") as handle:
        for number, line in enumerate(handle, 1):
            text = line.split("#", 1)[0].strip()
            if not text:
                continue
            parts = text.split("/")
            if len(parts) != 3:
                errors.append("{}:{}: 格式应为 <namespace>/<Secret 名>/<key>，实际是 {}".format(REGISTRY, number, text))
                continue
            entries.append(tuple(parts))
    return entries, errors


def check(root_dir):
    configmaps, secrets = load(root_dir)
    entries, errors = read_registry(root_dir)
    if entries is None:
        return 0, errors

    registered = set(entries)

    # 1) ConfigMap 里不许有占位值——它是直接生效的
    for (namespace, name), data in sorted(configmaps.items()):
        for key, value in sorted(data.items()):
            if is_placeholder(key, value):
                errors.append("ConfigMap {}/{}: {} = {!r} 是占位值，ConfigMap 直接生效，"
                              "这里不能留占位（凭据该放 Secret）".format(namespace, name, key, value))

    # 2) Secret 里判为占位的项必须在登记表里
    found = set()
    for (namespace, name), data in sorted(secrets.items()):
        for key, value in sorted(data.items()):
            if not is_placeholder(key, value):
                continue
            item = (namespace, name, key)
            found.add(item)
            if item not in registered:
                errors.append("Secret {}/{}: {} = {!r} 是占位值但没登记——上线前会漏换，"
                              "请在 {} 里加一行".format(namespace, name, key, value, REGISTRY))

    # 3) 登记了的项必须仍在 Secret 里、且仍是占位
    for namespace, name, key in sorted(registered):
        data = secrets.get((namespace, name))
        if data is None:
            errors.append("登记表里的 {}/{} 在清单里找不到这个 Secret".format(namespace, name))
            continue
        if key not in data:
            errors.append("登记表里的 {}/{}/{} 在清单里找不到这个 key".format(namespace, name, key))
            continue
        if not is_placeholder(key, data[key]):
            errors.append("登记表里的 {}/{}/{} 现在是 {!r}，不再是占位值——"
                          "要么真凭据被提交进了仓库（必须撤掉），要么已经换过而登记表没删"
                          .format(namespace, name, key, data[key]))

    return len(found), errors


def selftest():
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        def write(rel, text):
            path = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)

        base = """apiVersion: v1
kind: ConfigMap
metadata:
  name: cm
  namespace: athena
data:
  LOG_PATH: /app/logs
{extra_cm}
---
apiVersion: v1
kind: Secret
metadata:
  name: sec
  namespace: athena
stringData:
  DB_USERNAME: root
  DB_PASSWORD: {password}
{extra_sec}"""

        def manifest(password="change-me", extra_cm="", extra_sec=""):
            return base.format(password=password, extra_cm=extra_cm, extra_sec=extra_sec)

        # 1) 占位已登记 → 零错误
        write("deploy/kubernetes/10.yaml", manifest())
        write("deploy/kubernetes/placeholders.txt", "athena/sec/DB_PASSWORD\n")
        found, errors = check(tmp)
        if errors or found != 1:
            print("[placeholders] FAILED 自测：占位已登记时不该报错（found=%d）%s" % (found, errors))
            return 1

        # 2) 新增占位没登记
        write("deploy/kubernetes/10.yaml", manifest(extra_sec="  REDIS_PASSWORD: change-me\n"))
        _, errors = check(tmp)
        if not any("REDIS_PASSWORD" in item and "没登记" in item for item in errors):
            print("[placeholders] FAILED 自测：新增占位没被拦下 → %s" % errors)
            return 1

        # 3) 真凭据入仓（登记项不再是占位）
        write("deploy/kubernetes/10.yaml", manifest(password="Prod2026!x"))
        _, errors = check(tmp)
        if not any("不再是占位值" in item for item in errors):
            print("[placeholders] FAILED 自测：真凭据入仓没被拦下 → %s" % errors)
            return 1

        # 4) ConfigMap 里出现占位值
        write("deploy/kubernetes/10.yaml", manifest(extra_cm="  DB_PASSWORD: change-me"))
        _, errors = check(tmp)
        if not any("ConfigMap 直接生效" in item for item in errors):
            print("[placeholders] FAILED 自测：ConfigMap 占位没被拦下 → %s" % errors)
            return 1

        # 5) 登记表里写了不存在的 key
        write("deploy/kubernetes/10.yaml", manifest())
        write("deploy/kubernetes/placeholders.txt", "athena/sec/DB_PASSWORD\nathena/sec/REDIS_PASSWORD\n")
        _, errors = check(tmp)
        if not any("找不到这个 key" in item for item in errors):
            print("[placeholders] FAILED 自测：登记表悬空没被拦下 → %s" % errors)
            return 1

        # 6) 空字符串凭据也算占位
        write("deploy/kubernetes/10.yaml", manifest(password='""'))
        write("deploy/kubernetes/placeholders.txt", "athena/sec/DB_PASSWORD\n")
        found, errors = check(tmp)
        if errors or found != 1:
            print("[placeholders] FAILED 自测：空串占位没被识别 %s" % errors)
            return 1

        # 7) 长值里的 `>` 不许误报——回填 SQL 的 `p.count > 0` 曾经被判成占位值
        write("deploy/kubernetes/10.yaml", manifest(
            extra_cm='  backfill.sql: |\n    SELECT 1 FROM t WHERE p.count > 0 AND x > 1;'))
        write("deploy/kubernetes/placeholders.txt", "athena/sec/DB_PASSWORD\n")
        found, errors = check(tmp)
        if errors or found != 1:
            print("[placeholders] FAILED 自测：长值里的 > 被误判成占位 %s" % errors)
            return 1

    print("[placeholders] 自测 OK（已登记 / 未登记 / 真值入仓 / ConfigMap 占位 / 登记悬空 / 空串 / 长值不误报 七种都判对）")
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()

    if args.selftest:
        return selftest()

    found, errors = check(args.root)
    print("[placeholders] 登记表里 %d 项占位值，全部仍在 Secret 里且仍是占位" % found)
    if errors:
        for item in errors:
            print("[placeholders] FAILED " + item)
        return 1
    print("[placeholders] OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
