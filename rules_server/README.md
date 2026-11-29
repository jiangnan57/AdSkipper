# 秒跳规则库

App 里「规则管理 → 获取最新规则」拉的就是本目录的 `rules.json`。

**规则内容来自上游 GKD 订阅**（[Lin-arm/GKD_subscription](https://github.com/Lin-arm/GKD_subscription)），
不再自己维护一套。这里只做一件事：把上游的选择器规则转成秒跳引擎能吃的关键词。

```
rules_server/
  rules.json      产物，脚本生成，不要手改
  overrides.json  自己补的少量规则（可选，见下）
```

## 为什么不再自己维护

自己的库是「社区快照 + 手写 19 条」，覆盖就停在 19 个 App，而且快照来源已经
停止维护。上游 GKD 订阅有 1000+ 个 App 的规则、每天在更新，把它转过来，
覆盖面和维护成本都更好。

底下的 `base.json`（社区快照）已经删除：它来自一个归档且**没有 LICENSE** 的仓库，
原样再分发在著作权上站不住。现在 `rules.json` 里只有从 GKD 订阅派生的内容。

## 更新规则

```bash
python tools/import_gkd.py                      # 拉最新上游并生成
python tools/import_gkd.py --src .tmp/gkd.json5 # 用本地文件（离线/调试）
python tools/import_gkd.py --dry-run            # 只看统计，不写文件
python tools/import_gkd.py --no-overrides       # 完全不合并自己的补丁
git add rules_server && git commit -m "规则库：跟进上游 vNNN" && git push
```

脚本做的事：

1. 解析上游 `dist/gkd.json5`（JSON5，用 `tools/json5.py` 手写解析，不 eval）
2. **只取「开屏广告-*」组**。上游还有青少年模式、更新提示、权限提示等组，
   一律不转——秒跳只做「跳过开屏广告」，多发一类能力就多一类误点和合规风险
3. 从选择器里抽 `[text*="跳过"]`、`[text="跳过"]`、`[vid="iv_close"]` 这类属性，
   翻成秒跳的关键词写法（`+开头` / `-结尾` / `=全等` / 无修饰=包含）
4. 丢弃纯结构选择器（`WebView >2 View > Button`、`:has()`、索引表达式）——
   秒跳引擎没有节点树选择器，硬凑只会误点
5. 文字词必须带「跳过 / 关闭 / 广告 / skip / close / ad」语义，
   否则会把「支持开发者」「第三方应用」这类推广弹窗当成开屏按钮
6. 内容变了才把 `version` +1，没变就保持原样

典型结果：约 140 个应用、170 条关键词、20 KB。

## overrides.json 是干什么的

上游订阅缺几个热门 App 的开屏规则（微博、优酷、今日头条、唯品会、大众点评），
它们的按钮是纯图标，上游用结构选择器写的，抽不成关键词。这几个在本文件里
有手写规则，默认会并进产物；不想要就加 `--no-overrides`。

格式和以前一样，只有 `apps[包名].splash.keywords` 会被读取：

```json
{
  "apps": {
    "com.example.app": {
      "name": "示例应用",
      "splash": { "keywords": ["跳过", "关闭广告", "tv_skip"] }
    }
  }
}
```

- 文字默认包含匹配；`+开头` / `-结尾` / `=全等`，`&` 连接多个条件
- 资源 id 直接写全名或片段（`com.x:id/skip` 或 `tv_skip`），按包含命中

## 上游变了怎么办

上游是 TypeScript 源文件构建出的单文件订阅，格式变了（比如 `groups` 改成
`apps[].groups`）脚本会报错而不是静默产出空库。`--dry-run` 先看统计：

```
开屏组 186 / 规则 329 / 抽到关键词 170 / 丢弃 159
可用应用：134
```

「抽到关键词」占比明显下降，说明上游改了选择器写法，需要看几条样本再调
`ATTR` 正则。**绝不要在可用应用为 0 时提交**——脚本本身也会中止。

## 地址

四路拉同一份文件，App 里按顺序试：

```
https://raw.githubusercontent.com/jiangnan57/AdSkipper/main/rules_server/rules.json   ← 不吃 CDN 缓存
https://jiangnan57.github.io/AdSkipper/rules_server/rules.json                       ← Pages，部署即刷
https://cdn.jsdelivr.net/gh/jiangnan57/AdSkipper@main/rules_server/rules.json         ← 国内最快，但会旧
https://fastly.jsdelivr.net/gh/jiangnan57/AdSkipper@main/rules_server/rules.json
```

- **自动同步**用 jsDelivr 打头（国内稳，晚几小时无所谓）
- **手动「获取最新规则」**用 raw / Pages 打头（push 完立刻要看到）
- jsDelivr 对 `@main` 的缓存约 12 小时，`purge.jsdelivr.net` 清不掉——
  它缓存的是「main 指向哪个 commit」，不是文件本身。
- raw 在国内时不时被 TLS reset（真机日志 `Connection reset`），所以 Pages 是必要的第二路。

## 注意

规则是**可执行的界面指令**——它会真的在别的 App 上点下去。
所以：只接受 https；只转「开屏广告」组；只在自己确认过的文案上放行。
拿不准的规则，先在真机上用「自检」看一遍命中位置，再决定要不要留。
