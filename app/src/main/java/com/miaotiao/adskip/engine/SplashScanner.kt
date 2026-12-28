package com.miaotiao.adskip.engine

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 开屏广告识别器。
 *
 * 一次遍历（Access.walk）拿全树，规则匹配和启发式判断都用这同一棵树。
 * 所有扫描都通过 NodePool 追踪跨进程节点：结果最多保留 6 个候选，
 * 其余节点在 scan 返回前释放，候选节点由调用方用 recycle(result) 释放。
 *
 * 性能（v1.11.0）：
 * · 节点属性只读一次 —— 先拍成 [NodeView] 快照，页面统计、规则命中、
 *   启发式三遍都吃快照，不再各自去问 AccessibilityNodeInfo 要 text / desc /
 *   viewId / bounds（全是 JNI 调用，还要为每个节点新建 Rect）。
 * · 热路径上的正则全部换成子串 / 字符扫描：AD 词、倒计时、× 图标、
 *   关闭词、底部导航词。语义不变，但不再为每个节点建一次 Matcher。
 */
object SplashScanner {

    class Candidate(
        val node: AccessibilityNodeInfo,
        val score: Int,
        val byRule: Boolean,
        val reason: String,
        val label: String,
        val rect: android.graphics.Rect
    )

    class Result(
        val nodes: Int,
        val costMs: Long,
        val best: Candidate?,
        val candidates: List<Candidate>,
        val bigArea: Long,
        val full: Boolean = true,
        val contentPage: Boolean = false,
        /** 这页里有没有广告 SDK 的痕迹（见 [AdFingerprint]）。v1.4.0 只记日志 */
        val adFingerprint: Boolean = false,
        /**
         * 这页是不是**开屏广告页**（强标记：广告 SDK 的固定产物）。
         * 见 [SplashScanner] 的 splashMark。
         */
        val splashMark: Boolean = false,
        /**
         * 「跳过」是纯自绘按钮时的候选矩形（无文字、无 id、无描述）。
         *
         * 穿山甲竖屏开屏模板就是这么画的：一个 150×150 的圆形 View，
         * 「跳过」两个字用 Canvas 画上去，uiautomator 和
         * AccessibilityNodeInfo 里**一个字都看不到**。
         * 这类按钮靠关键词永远匹配不到，只能靠形状 + 位置认。
         */
        val drawSkip: android.graphics.Rect? = null
    )

    /**
     * 底部导航 / 频道栏的词。命中说明这是内容页，不是开屏页。
     * 原来是 `^(...)$` 正则，现在是 HashSet：查表即可。
     */
    private val TAB_WORDS = hashSetOf(
        "首页", "推荐", "我的", "关注", "消息", "发现", "书架", "书城", "分类",
        "短剧", "视频", "小说", "听书", "直播", "购物", "赚钱", "任务", "搜索",
        "排行", "榜单", "完本", "书单", "追更"
    )

    /** 广告佐证词（无大小写） */
    private val AD_SUB = arrayOf("广告", "推广", "赞助")

    /** 关闭广告专属词（无大小写） */
    private val CLOSE_SUB = arrayOf("跳过", "关闭广告", "关闭开屏")

    /** 纯 × 图标允许的字符 */
    private const val CLOSE_GLYPHS = "×✕✖✗xX✘"

    /** 打开后会把整树里每个带文字/id 的节点打进 logcat，抓广告控件时用 */
    const val DEBUG_NODES = false

    private const val REASON_X = "右上角×"

    /**
     * 对外入口：包住整轮遍历，保证「节点一定被释放」且「异常不会冒泡」。
     *
     * 无障碍节点是跨进程对象，界面切换的瞬间整棵树可能失效，读属性会抛
     * IllegalStateException。以前这种异常会一路冒到 requestScan，被当成
     * 「worker 线程不行」而永久切回主线程扫描——而主线程读窗口本来就是
     * 死锁高发路径，等于把一次偶发抖动变成整个服务卡死。
     *
     * 现在异常就地降级成「本轮没命中」，节点在 finally 里统一回收，
     * 扫描链按正常间隔继续，下一轮自己就恢复了。
     */
    fun scan(
        root: AccessibilityNodeInfo?,
        splash: SplashRule,
        screenW: Int,
        screenH: Int,
        allowHeuristic: Boolean = false,
        full: Boolean = true
    ): Result {
        val t0 = System.nanoTime()
        val pool = NodePool()
        return try {
            scanTree(root, splash, screenW, screenH, allowHeuristic, full, t0, pool)
        } catch (t: Throwable) {
            Log.w("AdSkip", "scan aborted: ${t.javaClass.simpleName}", t)
            Result(0, elapsed(t0), null, emptyList(), 0L)
        } finally {
            // scanTree 正常返回前已经 releaseExcept(top) 并把 all 清空，
            // 这里就是空操作；只有抛异常时 all 还满着，由它兜底释放。
            // 这样 root 以及遍历到一半拿到的节点都不会泄漏。
            pool.releaseExcept(emptyList())
        }
    }

    private fun scanTree(
        root: AccessibilityNodeInfo?,
        splash: SplashRule,
        screenW: Int,
        screenH: Int,
        allowHeuristic: Boolean,
        full: Boolean,
        t0: Long,
        pool: NodePool
    ): Result {
        if (root == null) return Result(0, 0L, null, emptyList(), 0L)
        val screenArea = screenW.toLong() * screenH
        if (screenArea <= 0L) {
            Access.recycle(root)
            return Result(0, 0L, null, emptyList(), 0L)
        }
        pool.track(root)

        // ---------------- 一次遍历拿全树
        //
        // 这里刻意不用系统的 findAccessibilityNodeInfosByViewId / ByText。
        // 那两个 API 在服务端做递归遍历，命中 WebView 页面时实测：
        //   ByViewId（3 个关键词 = 3 次全树遍历）→ 1269ms
        //   ByText                         → 3200ms
        // 而开屏广告整段只有 5 秒，卡一次就等于这一轮白扫。
        // 更糟的是按关键词逐个调用，等于把同一棵树重复遍历 N 次。
        //
        // 自己 walk + 本地匹配：oopz 广告页 61 个节点只要 114ms，
        // 而且整轮只遍历一次，viewId 和文字一起匹配完。
        val tree = Access.walk(root, Access.MAX_NODES)
        tree.forEach(pool::track)

        // 属性快照：后面三遍（统计 / 规则 / 启发式）都读它，不再重复碰节点
        val snaps = NodeView.of(tree)

        // ---------------- 页面特征统计（必须与规则命中解耦）
        //
        // 旧实现把统计放在慢路径里，而慢路径在「规则命中」时会提前 return，
        // 于是 contentPage 永远是 false。
        //
        // 后果非常严重：通用规则的关键词含「跳过」「Skip」，
        // 内容页上只要出现任何一个「跳过」类控件，规则就会命中，
        // contentPage 就永远是 false → 「来源已经进入正片」这个标记
        // 永远置不上 → 防跳转把用户自己点的跳转也当成广告跳走弹回去。
        // 「番茄小说打开个人主页被弹回」「NFC 打开支付宝被弹回」
        // 这两类误伤的深层原因就在这里。
        //
        // 所以统计必须在规则命中判断**之前**算，和规则命中完全无关。
        val stats = pageStats(snaps, screenW, screenH, screenArea)

        // ---------------- 规则命中（本地匹配，零额外 IPC）
        val fast = ruleHits(snaps, splash, screenW, screenH, screenArea)
        if (fast.isNotEmpty()) {
            val top = rank(fast)
            val result = Result(
                tree.size, elapsed(t0), top.firstOrNull(), top, stats.bigArea,
                full = false, contentPage = stats.contentPage,
                adFingerprint = stats.adFingerprint,
                splashMark = stats.splashMark,
                drawSkip = stats.drawSkip
            )
            pool.releaseExcept(top)
            return result
        }
        if (!full && !allowHeuristic) {
            val result = Result(
                tree.size, elapsed(t0), null, emptyList(), stats.bigArea,
                full = false, contentPage = stats.contentPage,
                adFingerprint = stats.adFingerprint,
                splashMark = stats.splashMark,
                drawSkip = stats.drawSkip
            )
            pool.releaseExcept(emptyList())
            return result
        }

        // ---------------- 慢路径：在同一份快照上做启发式判断
        //
        // 页面统计已经在上面积好了，这里只补启发式候选。
        val maxAlgoArea = (screenArea * 0.06f).toLong()
        val ex = splash.ex

        val found = ArrayList<Candidate>(8)
        val algo = ArrayList<Candidate>(6)

        if (allowHeuristic) {
            for (s in snaps) {
                if (!s.visible) continue
                if (ex.isNotEmpty() && Matcher.hitAnySnap(ex, s.text, s.desc, s.vid)) continue
                heuristic(s, screenW, screenH, screenArea, maxAlgoArea)?.let(algo::add)
            }
        }

        // 启发式是「猜」，所以要求更硬：整页一张大图、几乎没有可点元素
        val strictAdPage = stats.bigArea >= screenArea * 0.70f &&
            stats.clickable <= 4 && !stats.contentPage
        if (allowHeuristic && strictAdPage) {
            for (a in algo) {
                if (a.score > 1100) continue
                // 纯图标 ×：页面上没出现「广告」字样就当它是顶栏图标，不点
                if (a.reason == REASON_X && !stats.adSignal) continue
                found.add(a)
            }
        }

        val top = rank(found)
        val result = Result(
            stats.count, elapsed(t0), top.firstOrNull(), top, stats.bigArea,
            full = true, contentPage = stats.contentPage,
            adFingerprint = stats.adFingerprint,
            splashMark = stats.splashMark,
            drawSkip = stats.drawSkip
        )
        pool.releaseExcept(top)
        return result
    }

    /**
     * 页面特征统计。
     *
     * 单独抽出来的原因见调用处：内容页判定**不能**依赖「规则有没有命中」。
     */
    private class PageStats(
        val count: Int,
        val bigArea: Long,
        val scrollArea: Long,
        val clickable: Int,
        val textCount: Int,
        val tabHits: Int,
        val adSignal: Boolean,
        val contentPage: Boolean,
        val adFingerprint: Boolean = false,
        val splashMark: Boolean = false,
        val drawSkip: android.graphics.Rect? = null
    )

    private fun pageStats(
        snaps: List<NodeView>,
        screenW: Int,
        screenH: Int,
        screenArea: Long
    ): PageStats {
        var bigArea = 0L
        var scrollArea = 0L
        var clickable = 0
        var count = 0
        var textCount = 0
        var tabHits = 0
        var adSignal = false
        var adFingerprint = false
        var splashMark = false
        // 自绘跳过按钮：方形、小、贴边。取「面积最小的那个」——
        // 跳过按钮总是广告页上最小的那个方形可点元素。
        var drawSkip: android.graphics.Rect? = null
        var drawSkipArea = Long.MAX_VALUE
        val bottomBarLine = screenH * 0.80f

        for (i in snaps.indices) {
            val s = snaps[i]
            count++
            if (!s.visible) continue
            val area = s.area

            if (s.clickable) clickable++
            if (s.scrollable && area > scrollArea) scrollArea = area

            val text = s.text
            val desc = s.desc
            val vid = s.vid
            val hasText = !text.isNullOrBlank() || !desc.isNullOrBlank()

            // 广告 SDK 指纹：顺手判，零额外 IPC。短路写法是为了少一次
            // className 读取——绝大多数节点 id 就够判了。
            if (!adFingerprint) {
                if (AdFingerprint.hit(vid) ||
                    AdFingerprint.hit(runCatching { s.node.className?.toString() }.getOrNull())
                ) {
                    adFingerprint = true
                }
            }

            if (hasText) {
                textCount++
                val t = text
                if (t != null && t.length <= 24) {
                    if (hasAdWord(t)) adSignal = true
                    if (s.top > bottomBarLine && isTabWord(t)) tabHits++
                    // 开屏广告页的强标记：正常内容页不会出现这几句
                    if (!splashMark && DrawSkip.markOf(t)) splashMark = true
                }
                val d = desc
                if (d != null && d.length <= 24 && hasAdWord(d)) adSignal = true
            }

            // 广告 SDK 的容器 id / 描述，也是开屏广告的强标记。
            // 实测小红书那条开屏广告：`id_splash_bottom_logo`（穿山甲固定 id）
            // + `desc=NativeVideoAdView`，两句都在。
            if (!splashMark && DrawSkip.markOfId(vid)) splashMark = true
            if (!splashMark && DrawSkip.markOfDesc(desc)) splashMark = true

            // 纯自绘的「跳过」按钮：可点、但既没文字也没 id 也没描述。
            // 形状判据（圆形/方形 + 小 + 贴边）是唯一能用的线索。
            if (s.clickable && !hasText && vid.isNullOrBlank() &&
                area < drawSkipArea &&
                DrawSkip.shapeOk(
                    s.width, s.height, (s.left + s.right) shr 1,
                    s.top, s.bottom, screenW, screenH
                )
            ) {
                drawSkipArea = area
                drawSkip = s.toRect()
            }

            // 诊断：把带文字 / 带 id 的节点原样打出来，用来确认
            // 「跳过」按钮到底在不在树里、是什么形态
            if (DEBUG_NODES && (hasText || !vid.isNullOrBlank())) {
                Log.d(
                    "AdSkip",
                    "node t=${text} d=${desc} id=${vid} clk=${s.clickable} " +
                        "area=${area} r=${s.top},${s.left},${s.right},${s.bottom}"
                )
            }

            if (!hasText && vid.isNullOrBlank() && area > bigArea) bigArea = area
        }

        // 内容页判定：可滚列表 / 入口多 / 底部有导航栏 / 文字密集，
        // 任一命中都不认为这是开屏页（阈值比以前更严，误点的代价大于漏跳）
        val contentPage = scrollArea >= screenArea * 0.22f ||
            clickable > 6 || tabHits > 0 || textCount > 55

        return PageStats(
            count, bigArea, scrollArea, clickable, textCount, tabHits, adSignal, contentPage,
            adFingerprint, splashMark, drawSkip
        )
    }

    /** 调用方使用完 best / candidates 后调用，幂等且不会重复释放同一对象。 */
    fun recycle(result: Result) {
        val seen = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        for (candidate in result.candidates) {
            if (seen.add(candidate.node)) Access.recycle(candidate.node)
        }
    }

    /**
     * 追踪本轮扫描拿到的所有节点。
     *
     * 用 IdentityHashMap 去重是必须的：同一节点可能被「id 检索」和「文本检索」
     * 各返回一次，也可能被多个关键词命中，`track` 就会被调用多次。
     * 旧实现直接 addAll 到 ArrayList，`releaseExcept` 于是对同一个节点
     * recycle 两遍——虽然 runCatching 吞掉了 IllegalStateException，
     * 但被提前回收的节点在后续规则里再读属性就只能拿到 null，
     * 表现为「弹窗规则明明配了却不生效」，排查起来毫无线索。
     *
     * releaseExcept 调用后会清空 all / seen，所以可以重复调用（scan 的
     * finally 就靠这个特性做异常兜底），不会把已经交给调用方的候选释放掉。
     */
    private class NodePool {
        private val seen = Collections.newSetFromMap(
            IdentityHashMap<AccessibilityNodeInfo, Boolean>()
        )
        private val all = ArrayList<AccessibilityNodeInfo>(128)

        fun track(node: AccessibilityNodeInfo) {
            if (seen.add(node)) all.add(node)
        }

        fun releaseExcept(keep: List<Candidate>) {
            val retained = Collections.newSetFromMap(
                IdentityHashMap<AccessibilityNodeInfo, Boolean>()
            )
            keep.forEach { retained.add(it.node) }
            all.forEach { node ->
                if (!retained.contains(node)) Access.recycle(node)
            }
            all.clear()
            seen.clear()
        }
    }

    /**
     * 规则命中：在已经遍历好的节点树（快照）上做本地匹配。
     *
     * 这里不做任何系统检索（findAccessibilityNodeInfosByViewId / ByText），
     * 全部用 Matcher 在本地比对 text / contentDescription / viewIdResourceName。
     *
     * 为什么：那两个 API 在服务端做递归遍历，命中 WebView 页面时实测
     * ByViewId（oopz 的 3 个关键词 = 3 次全树遍历）要 1269ms，ByText 要 3200ms，
     * 而开屏广告整段只有 5 秒。改成本地匹配后，同样 61 个节点只要 114ms，
     * 而且只遍历一次树——viewId 和文字一起匹配完。
     */
    private fun ruleHits(
        snaps: List<NodeView>,
        splash: SplashRule,
        screenW: Int,
        screenH: Int,
        screenArea: Long
    ): List<Candidate> {
        val kw = splash.kw
        if (kw.isEmpty()) return emptyList()
        val ex = splash.ex
        val maxRuleArea = (screenArea * 0.22f).toLong()
        val out = ArrayList<Candidate>(4)

        for (i in snaps.indices) {
            val s = snaps[i]
            val hit = Matcher.firstHitSnap(kw, s.text, s.desc, s.vid) ?: continue
            if (ex.isNotEmpty() && Matcher.hitAnySnap(ex, s.text, s.desc, s.vid)) continue
            val vid = s.vid
            val label = labelOf(s)
            // 安全判断必须吃**完整**文案：label() 会截断到 14 个字，
            // 一旦危险动词被切在 14 字之后，判据就等于瞎了。
            val txt = s.text?.toString()
            val desc = s.desc?.toString()
            val full = when {
                !txt.isNullOrBlank() -> txt
                !desc.isNullOrBlank() -> desc
                else -> vid ?: ""
            }
            // 跳过关闭键的文案一定很短：「跳过 5」「Skip Ad」「关闭广告」。
            // 长文案必然是正文 / 聊天消息 / 标题 / 描述，哪怕里面含 Skip 也不能点。
            // 这是 QQ 误点的直接原因：一条 `[jiangnan57/AdSkipper] Run failed`
            // 的 GitHub 通知被当成跳过按钮点了下去。
            // 注意：这里原来写的是 label.length（已被 take(14) 截断），
            // 所以 > 20 永远不成立——这道闸门一直是死的。改用完整文案。
            // 按控件 id 命中的不受此限（id 本身就是广告专用的）。
            val onId = vid != null && hit.hit(vid)
            if (!onId && full.length > 12) continue
            val area = s.area
            if (area <= 0L || area > maxRuleArea) continue
            // 系统文本检索是「包含」匹配，容易把「关闭评论」「分类」带出来，
            // 这里做一次同样的通用词拦截；含「退出 / 返回 / 书架」的文案
            // 一律否决（见 SafeWords.VETO_WORD）。
            //
            // text 和 contentDescription 必须**分别**判：番茄那个节点是文字为空、
            // 只有 contentDescription 写「点击关闭广告并退出小说」；
            // 而有的 App 反过来，文字是「关闭广告」、描述里才带「并退出」。
            // 只看其中一个就会漏掉另一半。
            if (SafeWords.isUnsafe(txt) || SafeWords.isUnsafe(desc)) continue
            out.add(
                Candidate(
                    s.node,
                    ruleScore(s, area, screenArea, screenW, screenH, hit, vid),
                    true, hit.raw, label,
                    // 必须拷贝：快照里的坐标只是四个 int，这里生成独立 Rect
                    // 交给候选，不会像旧实现那样所有候选共享循环外的临时 Rect。
                    s.toRect()
                )
            )
        }
        return out
    }

    private fun ruleScore(
        s: NodeView,
        area: Long,
        screenArea: Long,
        screenW: Int,
        screenH: Int,
        hit: Matcher.Keyword,
        vid: String?
    ): Int {
        var score = 0
        val onId = vid != null && hit.hit(vid)
        if (!onId) score += 40
        score += (area * 400L / screenArea).toInt()
        score += (s.centerY / screenH * 120f).toInt()
        if (s.centerX < screenW * 0.45f) score += 24
        if (!s.clickable) score += 12
        return score
    }

    private fun rank(list: List<Candidate>): List<Candidate> =
        list.sortedWith(compareBy<Candidate>({ if (it.byRule) 0 else 1 }, { it.score }))
            .distinctBy { "${it.rect.left},${it.rect.top},${it.rect.right},${it.rect.bottom}" }
            .take(6)

    private fun labelOf(s: NodeView): String {
        val t = s.text
        if (!t.isNullOrBlank()) return t.toString().take(14)
        val d = s.desc
        if (!d.isNullOrBlank()) return d.toString().take(14)
        val v = s.vid
        if (!v.isNullOrBlank()) return v.substringAfterLast('/')
        return runCatching { s.node.className?.toString() }.getOrNull()
            ?.substringAfterLast('.') ?: "节点"
    }

    private fun heuristic(
        s: NodeView,
        screenW: Int,
        screenH: Int,
        screenArea: Long,
        maxArea: Long
    ): Candidate? {
        val area = s.area
        if (area < 120L || area > maxArea) return null

        val cx = s.centerX
        val cy = s.centerY

        // 开屏广告的关闭/跳过只可能落在两个角：右上角（×）和右下角（跳过）。
        // 评论区、详情页、弹窗的关闭按钮大多在屏幕中部或左上——
        // 这一刀能挡掉之前绝大部分误点（抖音评论区、番茄点赞都是这么中招的）。
        val inTopRight = cx > screenW * 0.74f && cy < screenH * 0.20f
        val inBottomRight = cx > screenW * 0.58f && cy > screenH * 0.78f
        if (!inTopRight && !inBottomRight) return null
        if (inTopRight && area > screenArea * 0.035f) return null
        if (area > screenArea * 0.05f) return null

        val text = s.text
        val desc = s.desc
        val vid = s.vid
        val label = labelOf(s)

        val countdown = text != null && isCountdown(text.trim())

        // 严格判据：文案里带「跳过 / 关闭广告」这类广告专属词
        val strictClose = (text != null && hasCloseToken(text)) ||
            (desc != null && hasCloseToken(desc)) ||
            (vid != null && hasCloseToken(vid))

        // 宽松判据：只在右上角成立的「× 图形 / 关闭描述」。
        // 开屏广告里很常见「只有一个 ✕ 图标、描述是关闭」，这类按钮必须留一条路，
        // 否则整版只剩一个图标就永远跳不过（测试用例 #5）。
        // 位置限死在右上角，就是为了不碰评论区的关闭 ×（那在屏幕中部）。
        val textStr = text?.toString()?.trim()
        val descStr = desc?.toString()?.trim()
        val softClose = inTopRight && (
            (textStr != null && isCloseGlyph(textStr)) ||
                textStr == "关闭" ||
                descStr == "关闭" ||
                descStr.equals("close", ignoreCase = true)
            )

        val closeWord = strictClose || softClose
        val xIcon = text.isNullOrBlank() && desc.isNullOrBlank() &&
            inTopRight && area <= screenArea * 0.02f

        if (!countdown && !closeWord && !xIcon) return null
        // 否决词的优先级高于「已经判定成关闭控件」——番茄阅读页那个
        // 「点击关闭广告并退出小说」在右上角、面积也小，能过 strictClose，
        // 一旦放过就是退出到书架。text 和描述分别判，理由见 ruleHits。
        if (SafeWords.isVetoed(text?.toString()) || SafeWords.isVetoed(desc?.toString())) return null
        // 通用界面词（分类 / 新对话 / 评论…）一律不点；
        // 已经判定成关闭控件的除外（它的文案本身就是「关闭 / ×」）
        if (!closeWord && SafeWords.isUnsafe(label)) return null

        var score = 1000
        if (countdown) score -= 130
        if (closeWord) score -= 70
        if (xIcon) score -= 10
        score += (area * 200L / screenArea).toInt()
        score += (cy / screenH * 100f).toInt()
        if (cx > screenW * 0.72f) score -= 25
        // 左上角的「返回」和右下角的「跳过」长得像，位置分要拉开
        if (cy > screenH * 0.70f) score -= 15
        if (!s.clickable && !Access.hasClickableAncestor(s.node, recyclePath = false)) score += 150

        val reason = when {
            closeWord -> "跳过词"
            countdown -> "倒计时"
            else -> REASON_X
        }
        return Candidate(s.node, score, false, reason, label, s.toRect())
    }

    // ------------------------------------------------------------ 文本判据（零正则）

    /** 等价于 `(?i)\bAD\b|广告|推广|赞助|sponsor` */
    private fun hasAdWord(cs: CharSequence): Boolean {
        for (i in AD_SUB.indices) if (cs.contains(AD_SUB[i])) return true
        if (cs.contains("sponsor", ignoreCase = true)) return true
        var i = 0
        val last = cs.length - 2
        while (i <= last) {
            if ((cs[i] == 'a' || cs[i] == 'A') && (cs[i + 1] == 'd' || cs[i + 1] == 'D')) {
                val beforeOk = i == 0 || !isAsciiWordChar(cs[i - 1])
                val afterOk = i + 2 >= cs.length || !isAsciiWordChar(cs[i + 2])
                if (beforeOk && afterOk) return true
            }
            i++
        }
        return false
    }

    /** Java 正则默认 \b 认的是 ASCII 词字符 */
    private fun isAsciiWordChar(c: Char): Boolean =
        (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'

    /** 等价于 `^\d{1,2}\s*[sS秒]?$`（入参已 trim） */
    private fun isCountdown(cs: CharSequence): Boolean {
        var i = 0
        var digits = 0
        while (i < cs.length && cs[i] in '0'..'9') {
            digits++
            i++
        }
        if (digits < 1 || digits > 2) return false
        while (i < cs.length && cs[i].isWhitespace()) i++
        if (i < cs.length) {
            val c = cs[i]
            if (c != 's' && c != 'S' && c != '秒') return false
            i++
        }
        return i == cs.length
    }

    /** 等价于 `^[×✕✖✗xX✘]+$` */
    private fun isCloseGlyph(s: String): Boolean {
        if (s.isEmpty()) return false
        for (i in s.indices) if (CLOSE_GLYPHS.indexOf(s[i]) < 0) return false
        return true
    }

    /** 等价于 `(?i)skip|dismiss|跳过|关闭广告|关闭开屏` */
    private fun hasCloseToken(cs: CharSequence): Boolean {
        for (i in CLOSE_SUB.indices) if (cs.contains(CLOSE_SUB[i])) return true
        return cs.contains("skip", ignoreCase = true) || cs.contains("dismiss", ignoreCase = true)
    }

    /** 底部导航词：trim 后整词相等 */
    private fun isTabWord(cs: CharSequence): Boolean {
        val t = cs.trim()
        if (t.length !in 2..4) return false
        for (i in TAB_WORDS) if (t.contentEquals(i)) return true
        return false
    }

    private fun elapsed(t0: Long): Long = (System.nanoTime() - t0) / 1_000_000L
}
