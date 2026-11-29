#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把 GKD 订阅（dist/gkd.json5）转成秒跳自己的 rules.json。

为什么走「构建期转换」而不是让 App 直接读 GKD 订阅：
  GKD 的 matches 是选择器语法（`@[vid="iv_close"] - [vid="rl_ad"]`、
  `WebView >2 View > Button`），对父子关系、索引、可见性都有要求。
  秒跳的引擎只有「文字/描述/资源 id 的包含匹配」，没有节点树选择器。
  与其在手机上解析一门完整的选择器语言（慢、且和 GKD 语义对不齐），
  不如在构建期把能确定表达的部分抽成关键词，把做不到的结构选择器丢掉。

只取「开屏广告-*」组：
  这个库里还有青少年模式、更新提示、权限提示等组。秒跳的定位是跳过开屏广告，
  多发一类能力就多一类误点和合规风险（见 README 里的边界说明）。

用法：
  python tools/import_gkd.py                       # 拉默认订阅并生成
  python tools/import_gkd.py --src .tmp/gkd.json5  # 用本地文件
  python tools/import_gkd.py --dry-run             # 只看统计，不写文件
  python tools/import_gkd.py --with-overrides      # 额外合并 overrides.json
"""

import argparse
import json
import os
import re
import sys
import time
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import json5  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "rules_server", "rules.json")
OVERRIDES = os.path.join(ROOT, "rules_server", "overrides.json")

# 上游订阅：Lin-arm/GKD_subscription，收录与开屏规则数都是这批里最多的，
# 且仍在日更（其余几个要么归档、要么开屏组很少）。
DEFAULT_URLS = [
    "https://cdn.jsdelivr.net/gh/Lin-arm/GKD_subscription@main/dist/gkd.json5",
    "https://raw.githubusercontent.com/Lin-arm/GKD_subscription/main/dist/gkd.json5",
]

SPLASH_PREFIX = "开屏广告"
MAX_KW_PER_APP = 30
# 每应用最多留几条「暂不支持」的结构选择器，防止文件被撑大
MAX_ADV_PER_APP = 12

# [text*="跳过"] / [text="跳过"] / [text^="跳过 "] / [vid="iv_close"]
# 注意 `*=` 是一个整体：`*` 后面紧跟 `=`，不是 `*` 再跟一个 `=`。
# `id=` 和 `vid=` 是同一件事的两种写法（GKD 两种都吃），华为系用的就是
# `[id="com.huawei.hms.ads.uiengine:id/hiad_skip_text"]`，不认的话整片漏掉。
ATTR = re.compile(r'\[(text|desc|vid|id)\s*(\*|\^|\$)?\s*=\s*"([^"]{1,64})"')

# 这些词抽出来没有任何定位意义（"跳过"这类核心词不能禁：开屏规则里
# 绝大多数就是 `[text*="跳过"]`，禁掉等于把整份订阅清空）
BAN_WORDS = {"", "true", "false", "null", "x", "×", "X", "✕", "✖", "广告"}

# 资源 id 只收带语义的：`iv_close`、`skip_view`、`ad_skip` 这类。
# 随机短 id（`a1`、`iv`）在别的界面上也大量存在，收进去等于埋雷。
VID_HINT = re.compile(r"(skip|close|ad|splash|jump|pass)", re.I)

# 长 id 只收「按钮名」，不收「容器名」。
# `ksad_splash_circle_skip_view` 点了是跳过，`ksad_splash_root_container`
# 点了是开广告——后者宁可漏，不能点。
BTN_HINT = re.compile(r"(skip|close|jump|pass)", re.I)

# 文字词必须带「跳过 / 关闭 / 广告」这类语义。
# 不加这层会捞进「支持开发者」「第三方应用」「点击即可进入」——
# 它们是同一个组里的推广弹窗，不是开屏按钮，留着只会在开屏页乱点。
WORD_HINT = re.compile(r"(跳过|跳過|skip|关闭|close|广告|ad)", re.I)


def clean_value(kind, value):
    v = value.strip()
    # 文字词短（按钮上最多五六个字）；资源 id 可以很长，
    # `ksad_splash_circle_skip_view`、`imageButton_popup_close` 都是真的跳过按钮，
    # 按 12 字符卡会整片漏掉。
    limit = 64 if kind == "vid" else 12
    if not (1 <= len(v) <= limit):
        return None
    if v.lower() in BAN_WORDS:
        return None
    if any(ch in v for ch in '|[]()@"\'\\'):
        return None
    if v.isdigit():
        return None
    # 纯符号（去掉标点后为空）
    if not any(ch.isalnum() for ch in v):
        return None
    if kind == "vid":
        if len(v) < 5 or not VID_HINT.search(v):
            return None
        if len(v) > 12 and not BTN_HINT.search(v):
            return None
        return v
    if not WORD_HINT.search(v):
        return None
    return v


def keyword_expr(kind, op, value):
    """把 GKD 的属性选择器翻成秒跳关键词写法。

    秒跳的修饰符：+ 开头 / - 结尾 / = 完全相等 / 无修饰 = 包含。
    GKD 的 text*= 是包含，text= 是相等，text^= 是开头，text$= 是结尾。
    """
    if kind == "id":
        # `com.huawei.hms.ads.uiengine:id/hiad_skip_text` → `hiad_skip_text`
        name = value.rsplit("/", 1)[-1]
        # `id=` 常被写成「旁边那个广告容器在哪」的参照物
        # （`@[vid="ivClose"] - * >2 [id="inmobi-ad"]`），点了就是打开广告。
        # 这里只认按钮名，宁漏不点。
        if not BTN_HINT.search(name):
            return None
        value = name
        kind = "vid"
    v = clean_value(kind, value)
    if v is None:
        return None
    if kind == "vid":
        # 资源 id 本身就按包含匹配（viewIdResourceName 是 com.x:id/iv_close）
        return v
    if op == "=":
        return "=" + v
    if op == "^":
        return "+" + v
    if op == "$":
        return "-" + v
    return v


def matches_text(rule):
    m = rule.get("matches")
    if isinstance(m, list):
        return " || ".join(str(x) for x in m)
    return m or ""


def rules_of(group):
    out = []
    for r in group.get("rules") or []:
        if isinstance(r, str):
            out.append({"matches": r})
        elif isinstance(r, dict):
            out.append(r)
    return out


def selector_of(rule):
    """取规则的定位表达式，兼认 `matches` 和 `anyMatches`。

    有 20 条开屏规则只写了 `anyMatches`（同一个组里的备选写法），
    只读 `matches` 会把它们当成空规则扔掉。
    """
    t = matches_text(rule)
    if t:
        return t
    m = rule.get("anyMatches")
    if isinstance(m, list) and m:
        return " || ".join(str(x) for x in m)
    if isinstance(m, str):
        return m
    return ""


def advanced_entry(rule, text):
    """存下「暂时用不了」的结构选择器，等引擎支持后直接用。

    只留定位用得上的字段：matches / activityIds / excludeMatches。
    体积按条数封顶，不让这一层把文件撑大一倍。
    """
    if not text:
        return None
    e = {"m": text[:600]}
    acts = rule.get("activityIds")
    if isinstance(acts, list) and acts:
        e["a"] = [str(x)[:120] for x in acts[:6]]
    elif isinstance(acts, str) and acts:
        e["a"] = [acts[:120]]
    exc = rule.get("excludeMatches")
    if isinstance(exc, list) and exc:
        e["x"] = [str(x)[:200] for x in exc[:4]]
    return e


def collect(sub):
    apps = sub.get("apps") or []
    if isinstance(apps, dict):
        apps = [dict(v, id=k) for k, v in apps.items()]

    result = {}
    stats = {"groups": 0, "rules": 0, "expr": 0, "dropped": 0, "advanced": 0}
    for app in apps:
        pkg = (app.get("id") or "").strip()
        if not pkg or len(pkg) > 200:
            continue
        exprs = []
        adv = []
        for g in app.get("groups") or []:
            if not (g.get("name") or "").startswith(SPLASH_PREFIX):
                continue
            stats["groups"] += 1
            for r in rules_of(g):
                stats["rules"] += 1
                text = selector_of(r)
                got = []
                for kind, op, value in ATTR.findall(text):
                    expr = keyword_expr(kind, op or "", value)
                    if expr:
                        got.append(expr)
                if got:
                    stats["expr"] += 1
                    exprs.extend(got)
                    continue
                stats["dropped"] += 1
                e = advanced_entry(r, text)
                if e:
                    adv.append(e)
        if not exprs:
            continue
        # 去重 + 优先保留明确带「跳过」语义的词，其余按出现顺序
        seen = set()
        uniq = []
        for e in exprs:
            if e in seen:
                continue
            seen.add(e)
            uniq.append(e)
        uniq.sort(key=lambda e: 0 if ("跳过" in e or "skip" in e.lower()) else 1)
        obj = {
            "name": (app.get("name") or "")[:60],
            "splash": {"keywords": uniq[:MAX_KW_PER_APP], "action": "click"},
        }
        # 用不了的结构选择器一起带上：现在的引擎会忽略这个字段，
        # 以后实现选择器匹配时不必重新解析上游。
        if adv:
            seen_m = set()
            keep = []
            for e in adv:
                if e["m"] in seen_m:
                    continue
                seen_m.add(e["m"])
                keep.append(e)
            obj["advanced"] = keep[:MAX_ADV_PER_APP]
            stats["advanced"] += len(obj["advanced"])
        result[pkg] = obj
    return result, stats


def load_source(src):
    if src and os.path.exists(src):
        return open(src, encoding="utf-8").read()
    if src and src.startswith("http"):
        urls = [src]
    else:
        urls = DEFAULT_URLS
    last = None
    for u in urls:
        try:
            req = urllib.request.Request(u, headers={"User-Agent": "AdSkipper-rules/1.0"})
            with urllib.request.urlopen(req, timeout=60) as resp:
                return resp.read().decode("utf-8")
        except Exception as e:  # noqa: BLE001
            last = e
            print("  镜像失败：%s -> %s" % (u.split("?")[0], e))
    raise SystemExit("拉取订阅失败：%s" % last)


def merge_overrides(apps):
    """把本地 overrides.json 并进结果。

    GKD 订阅恰好缺几个热门 App 的开屏规则（微博 / 优酷 / 今日头条 /
    唯品会 / 大众点评）——它们的按钮是纯图标，上游用结构选择器写的，
    抽不成关键词。这几个在 overrides.json 里本来就有手写规则，
    并进来比空着好。不想要就加 --no-overrides。
    """
    if not os.path.exists(OVERRIDES):
        return 0, []
    try:
        ov = json.load(open(OVERRIDES, encoding="utf-8"))
    except Exception as e:  # noqa: BLE001
        print("  overrides.json 解析失败，已跳过：%s" % e)
        return 0, []
    added = 0
    notes = []
    for pkg, obj in (ov.get("apps") or {}).items():
        if not isinstance(obj, dict):
            continue
        src = obj.get("splash") if isinstance(obj.get("splash"), dict) else obj
        kws = (src.get("keywords") or []) + (src.get("keywords_append") or [])
        kws = [k.strip() for k in kws if isinstance(k, str) and k.strip()]
        if not kws:
            continue
        target = apps.setdefault(
            pkg, {"name": obj.get("name", ""), "splash": {"keywords": [], "action": "click"}}
        )
        old = target["splash"]["keywords"]
        target["splash"]["keywords"] = (old + [k for k in kws if k not in old])[:MAX_KW_PER_APP]
        if not target.get("name"):
            target["name"] = obj.get("name", "")
        added += 1
        notes.append(pkg)
    return added, notes


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", default="", help="本地 gkd.json5 路径，或 http 地址")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--no-overrides", action="store_true", help="不合并 rules_server/overrides.json")
    args = ap.parse_args()

    raw = load_source(args.src)
    sub = json5.loads(raw)
    print("上游：%s  v%s  %d 个应用" % (sub.get("name"), sub.get("version"), len(sub.get("apps") or [])))

    apps, stats = collect(sub)
    print("开屏组 %d / 规则 %d / 抽到关键词 %d / 丢弃 %d（其中暂存备用 %d）" % (
        stats["groups"], stats["rules"], stats["expr"], stats["dropped"],
        stats.get("advanced", 0)))
    print("可用应用：%d" % len(apps))

    if not args.no_overrides:
        n, notes = merge_overrides(apps)
        print("合并 overrides：%d 个（%s）" % (n, ", ".join(notes[:6])))

    if not apps:
        raise SystemExit("没有抽到任何规则，中止（避免把空库推上去）")

    old = {}
    if os.path.exists(OUT):
        try:
            old = json.load(open(OUT, encoding="utf-8"))
        except Exception:  # noqa: BLE001
            old = {}

    payload = {
        "version": 0,
        "updatedAt": time.strftime("%Y-%m-%d"),
        "source": "Lin-arm/GKD_subscription v%s（仅开屏广告组）" % sub.get("version"),
        "apps": apps,
    }
    # 版本号只在内容变化时 +1：App 端「已是最新」才对得上
    body_now = json.dumps(payload["apps"], ensure_ascii=False, sort_keys=True)
    body_old = json.dumps(old.get("apps"), ensure_ascii=False, sort_keys=True) if old else ""
    payload["version"] = (old.get("version") or 0) + (1 if body_now != body_old else 0)
    if not old:
        payload["version"] = 1

    size = len(json.dumps(payload, ensure_ascii=False, indent=1).encode("utf-8"))
    print("version=%d  文件约 %.0f KB" % (payload["version"], size / 1024))

    if args.dry_run:
        sample = list(apps.items())[:3]
        for pkg, v in sample:
            print("  %s  %s  %s" % (pkg, v["name"], v["splash"]["keywords"][:8]))
        return

    with open(OUT, "w", encoding="utf-8", newline="\n") as f:
        json.dump(payload, f, ensure_ascii=False, indent=1)
        f.write("\n")
    print("已写入 %s" % os.path.relpath(OUT, ROOT))


if __name__ == "__main__":
    main()
