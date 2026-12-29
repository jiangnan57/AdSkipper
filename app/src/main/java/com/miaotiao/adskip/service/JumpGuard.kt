package com.miaotiao.adskip.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.miaotiao.adskip.data.AppLists
import com.miaotiao.adskip.data.InterceptLedger
import com.miaotiao.adskip.data.Prefs
import com.miaotiao.adskip.engine.GuardDecision
import com.miaotiao.adskip.engine.InputTrace
import com.miaotiao.adskip.engine.PairLedger
import com.miaotiao.adskip.util.SkipLog

/**
 * 防跳转。
 *
 * 原理很朴素：无障碍服务看不到 Intent，也看不到「摇一摇」的传感器事件，
 * 只能在前台包名已经变化之后补救——检测到跳去了应用商店/浏览器/广告落地页，
 * 就立刻按一次返回。所以真实表现是「闪一下再弹回来」，做不到零延迟拦截。
 *
 * 这一版重点解决「乱返回」和「该返回时没返回」：
 *
 *   1. 微信 / QQ / 支付宝里点小程序、点分享链接，本来就会跳到浏览器或商店，
 *      那是用户自己点的，不该被弹回来。这些 App 双向豁免（AppLists.USER_DRIVEN）。
 *   2. 浏览器作为目的地只在「广告高发的来源」里才拦（从浏览器跳浏览器、
 *      从邮件跳浏览器属于正常上网，一律放过）。
 *   3. 拦截窗口从 4 秒收紧到 2.5 秒，冷却从 1.5 秒放宽到 3 秒，
 *      避免连按返回把用户自己的页面也退掉。
 *   4. 新增「广告落地页」一类目的地（电商 / 内容 App）。这是为了
 *      WakeUp 课程表那类穿山甲「摇一摇」开屏广告：摇一下直接拉起淘宝/商店，
 *      传感器事件无障碍根本看不见，只能落地后按返回。
 *
 * **v1.3.4 的结构性修复**（都是「用户被莫名其妙弹回去」的真实投诉）：
 *
 *   A. **origin 追踪断链**。旧代码第一句就是
 *      `if (isBlocked(pkg)) { ...; return }`，命中就提前 return，
 *      于是「来源」永远记不上被拦名单里的那些包（抖音、番茄小说、淘宝……）。
 *      后果是 dt 一直拿一个错的时间戳算，判定全乱。现在改成
 *      **先用上一段来源做判定，判完再把来源换成当前 App**，两个职责彻底分开。
 *   B. **同包内切页被当成跳转**。旧代码每来一次窗口事件就重判一次，
 *      不管包名有没有变。「番茄小说打开个人主页」包名不变，
 *      却被拿上一个 App 的时间戳判成「跳到了落地页」→ 弹回。
 *      现在只有**包名真的变了**才判定。
 *   C. **支付宝被当成广告落地页**。它同时出现在「用户主动打开的名单」和
 *      「广告落地页名单」里，而落地页判断在前，NFC 唤起支付宝就被弹回去。
 *      现在用户主动打开的名单优先级最高，而且支付宝已经从落地页名单里移除。
 *   D. **内容型 App 与电商落地页拆开**。番茄小说、抖音、小红书这些
 *      用户点进去就是「想看」，误弹回代价远大于漏弹回，单独成组、门槛更高。
 *   E. 判定逻辑本身抽到了 `GuardDecision`（纯 Kotlin，无 Android 依赖），
 *      可以写单元测试覆盖各种时序组合，不用再靠真机碰运气复现。
 */
object JumpGuard {

    /**
     * 当前「来源 App」——上一个真正在前台的 App。
     *
     * 判定回退时用的就是它。注意它是**判定之前**的快照：
     * 先拿它判「这次跳转该不该弹回」，判完才把它换成新前台，
     * 否则来源会变成目的地自己，dt 永远算成 -1。
     *
     * 下面几个字段是跨线程共享的：主线程的 onForeground 读写它们，
     * 扫描线程的 noteContentPage 也写其中两个。所以都要 @Volatile，
     * 并且所有读写都放在 @Synchronized 方法里，避免
     * 「主线程刚换来源、扫描线程顺手把新来源标成已进正片」这种竞态。
     */
    @Volatile
    private var originPkg: String? = null

    /** 来源 App 进入前台的时刻 */
    @Volatile
    private var originAt = 0L

    /**
     * 来源 App 是否是**冷启动**进来的。
     *
     * 由 SkipAccessibilityService 直接告知（它知道上一个前台是不是桌面）。
     * 摇一摇广告只可能发生在冷启动阶段：用户点图标打开 App → 开屏广告渲染 →
     * 手一晃 → 直接拉起电商。
     */
    @Volatile
    private var originCold = false

    /**
     * 来源 App 是否已经「进入正片」。
     *
     * 由扫描器在来源 App 上扫到了正常内容页时置位（见 noteContentPage）。
     * 已经进入正片 = 用户正在正常使用它 = 之后的跳转多半是用户自己点的。
     *
     * **这个信号过去对被拦名单里的 App 完全失效**——因为旧代码的 origin
     * 断链，noteContentPage 里 `pkg == originPkg` 永远不成立。
     * 修好断链之后它才真正起作用，这是「番茄小说个人主页被弹回」的第二层根因。
     */
    @Volatile
    private var originSettled = false

    /**
     * 来源 App 是否确实被开屏监测覆盖过。
     *
     * 「仍在开屏阶段」这个结论必须有观察依据，不能靠时间猜：
     * 只有我们真的对来源 App 起过监测窗口、并且在那个窗口里
     * **始终没扫到内容页**，才能说它还停在开屏阶段。
     *
     * 反过来，压根没被监测过的来源（比如用户关掉了「跳过开屏广告」，
     * 或者该 App 没有任何规则），一律当作「不知道」，由
     * GuardDecision 的降级窗口兜底。
     */
    @Volatile
    private var originWatched = false

    /**
     * 上一次记录的「真正的前台 App 包名」。
     *
     * 用来判断这一次事件是不是**换了 App**。同一个 App 内部切 Activity
     * （个人主页、评论区、详情页）不算跳转。
     */
    @Volatile
    private var lastRealPkg: String? = null

    /** 上一次真正按下返回的时刻，用来防连按 */
    @Volatile
    private var lastBackAt = 0L

    /**
     * 最近一次在**哪个包**里看到过广告指纹，以及时刻。
     *
     * 来源来自 SplashScanner 的 `adFingerprint`（一次遍历、零额外 IPC）。
     * v1.4.0 只把它写进日志、并用来划分证据档位（HIGH/LOW），
     * 不单独决定拦不拦——指纹表还没经过一周影子数据校准。
     */
    @Volatile
    private var adSeenPkg: String? = null
    @Volatile
    private var adSeenAt = 0L

    /** 广告指纹的有效期：8 秒，与内置规则的开屏监测窗口一致 */
    private const val AD_SEEN_TTL_MS = 8_000L

    /**
     * 上一次被拦截时用的来源 App。
     *
     * 拦截之后三级兜底会把用户**重新拉回**这个 App，那是一次全新的冷启动
     * （进程可能已经被杀，开屏广告会重播一遍）。如果这时还按「不是冷启动」
     * 来判，紧接着的第二次摇一摇就漏拦了。
     *
     * 所以记下来，等它回到前台时重新武装成冷启动 + 仍在开屏期。
     */
    @Volatile
    private var restoringPkg: String? = null

    /** restoringPkg 的有效期：超过这个时间还没回去就作废 */
    private var restoringAt = 0L

    /** 弹回来源 App 的有效期：15 秒 */
    private const val RESTORE_TTL_MS = 15_000L

    /**
     * 最近的前台采样，用来识别多窗口 / 小窗场景。
     *
     * 小窗（自由窗口、分屏、游戏悬浮窗）下两块界面同时可见，前台包名会在
     * 两个 App 之间反复横跳。旧代码把每一次横跳都当成「换了 App」去判定，
     * 于是「番茄小说在游戏小窗里看」这种正常用法会被反复误判。
     * 判据见 [GuardDecision.isMultiWindow]。
     */
    private val flipHistory = ArrayDeque<GuardDecision.ForegroundSample>()

    /** 多窗口日志节流：这类场景会连续刷几十条，只记第一条 */
    private var lastMultiWindowLogAt = 0L

    private var launcherPkg: String? = null

    /**
     * 首帧不是 Activity 时暂存原始跳转，等同一包的真实 Activity 到来后补判。
     * 不能只存类名：此时 origin 已经切到目的地，必须保留最初的来源快照。
     */
    private data class PendingEntry(
        val context: GuardDecision.Context,
        val createdAt: Long
    )

    private var pendingEntry: PendingEntry? = null
    private const val ENTRY_RESOLVE_MS = 2_000L

    /**
     * 重复拦截熔断器。
     *
     * 1 分钟内同一个目的地被拦到第 3 次，就认定用户确实想进去，
     * 5 分钟内不再拦它。见 [GuardDecision.RepeatGuard]。
     *
     * 刻意不放进 reset()：用户回桌面再点，还是同一个意图，
     * 熔断该继续有效。
     */
    private val repeatGuard = GuardDecision.RepeatGuard()

    /**
     * (来源, 目的地) 配对账本。
     *
     * 与 [repeatGuard] 的区别：那个只看目的地，这个看方向。
     * 「WakeUp → 淘宝」被误拦不代表「抖音 → 淘宝」也会被误拦。
     */
    private val pairLedger = PairLedger()

    /** 拦截名单缓存，避免每次事件都重新解析字符串 */
    private var cachedRaw: String? = null
    private var cachedList: List<String> = emptyList()

    /**
     * 这次进目标 App，走的是不是「非 launcher 入口」（deeplink / scheme）。
     *
     * 桌面点图标、任务列表点回来 → launcher Activity；
     * 广告的 `alipays://`、`tbopen://` 这类 scheme，或者「在 App 中打开」链接
     * → 另一个入口 Activity（支付宝实测是
     * `com.alipay.mobile.quinox.SchemeLauncherActivity`）。
     *
     * 三条否决（v1.10.1，误拦修复）：
     * 1. className 未必是 Activity：弹窗、悬浮窗也会发 WINDOW_STATE_CHANGED，
     *    类名是 `android.widget.FrameLayout`、`com.tencent.mm.ui.widget.dialog.u3`
     *    这种（真机日志实测）。必须真的是这个包里登记过的 Activity 才算。
     * 2. 分享 / 转发类入口不算。
     * 3. 拿不到 launcher class 时返回 false = 不知道，不能凭「猜不出来」去拦。
     */
    private fun classifyEntry(
        service: SkipAccessibilityService,
        pkg: String,
        cls: String?
    ): GuardDecision.EntryKind {
        if (cls.isNullOrBlank()) return GuardDecision.EntryKind.UNKNOWN
        val full = GuardDecision.normalizeEntryClass(pkg, cls)
        // 分享/转发是明确用户动作，不需要等后续事件，也不进入广告 deeplink 分支。
        if (GuardDecision.isShareEntryClass(full)) return GuardDecision.EntryKind.LAUNCHER
        return runCatching {
            val launch = service.packageManager.getLaunchIntentForPackage(pkg)
                ?.component?.className ?: return GuardDecision.EntryKind.UNKNOWN
            val launchFull = GuardDecision.normalizeEntryClass(pkg, launch)
            // 必须先确认当前类确实是这个包登记过的 Activity。FrameLayout、
            // 微信 dialog 等窗口类名在这里返回 UNKNOWN，而不是被误判为 deeplink。
            service.packageManager.getActivityInfo(android.content.ComponentName(pkg, full), 0)
            if (launchFull == full) GuardDecision.EntryKind.LAUNCHER
            else GuardDecision.EntryKind.DEEPLINK
        }.getOrDefault(GuardDecision.EntryKind.UNKNOWN)
    }

    /**
     * 只有这条入口有本机「无输入、延迟自动拉起」的明确证据，可以不看当前广告指纹。
     * 其它 scheme 必须另有当前广告页证据，避免把支付、授权、分享一概当广告。
     */
    private fun isKnownAdScheme(pkg: String, cls: String?): Boolean {
        if (cls.isNullOrBlank() || pkg != "com.eg.android.AlipayGphone") return false
        return GuardDecision.normalizeEntryClass(pkg, cls) ==
            "com.alipay.mobile.quinox.SchemeLauncherActivity"
    }

    /** 只有这些操作面产生的跨包点击，才可否决一次 deeplink 拦截。 */
    private fun isTrustedInputSurface(pkg: String): Boolean =
        pkg == "com.android.systemui" || AppLists.isShell(pkg) || AppLists.isSystemUi(pkg)

    /**
     * 前台 App 变了。
     *
     * @param pkg 新的前台包名
     * @param cold 这个 App 是不是冷启动进来的（由 service 提供，它知道
     *   上一个前台是不是桌面）。这个信号只有 service 手里有，
     *   JumpGuard 自己猜不出来——猜错一次就是一次误回退。
     * @param className 窗口事件里的 Activity 类名，只有事件路径拿得到；
     *   轮询路径传 null。目前只用于区分 systemui 的「最近任务 / 通知栏」
     *   和「通知本体」，见 [GuardDecision.isUserSurface]。
     */
    @Synchronized
    fun onForeground(
        pkg: String,
        cold: Boolean,
        service: SkipAccessibilityService,
        className: String? = null
    ) {
        // 用户已经切到别的界面时，作废旧落地页尚未执行的延迟返回/HOME。
        service.noteRecoveryForeground(pkg)
        if (!Prefs.guardJump) return
        val now = SystemClock.uptimeMillis()

        // 回到桌面 = 清空上下文，避免从桌面打开商店被误拦
        if (pkg == launcherOf(service)) {
            reset()
            lastRealPkg = pkg
            return
        }
        if (pkg == service.packageName) return

        // ---- systemui：默认透明层，少数界面例外 ----
        //
        // 状态栏 / 导航栏 / 悬浮窗宿主都是 systemui。它盖在真实 App 上面，
        // 下面的 App 还在，所以默认**不动**来源上下文（动了就会漏拦）。
        //
        // 但「最近任务」「下拉通知栏」「控制中心」是用户**自己切 App 的地方**：
        // 从那里面点开淘宝，和从桌面点开淘宝没有区别。这时如果还留着
        // 上一个 App 当来源，又会拼出「冷启动 + 没进正片 + 落地很快」的假象
        // ——和负一屏那次事故一模一样（见 AppLists.SHELL 的注释）。
        //
        // 判据用**正向类名匹配**，不用「不是 heads-up 就算用户层」的反向写法：
        // 反向写法会把正在播广告时弹出来的通知也当成用户切页，来源被清空 → 漏拦。
        if (pkg == "com.android.systemui") {
            if (GuardDecision.GUARD_SYSTEMUI_AS_USER_SURFACE &&
                GuardDecision.isUserSurface(className)
            ) {
                android.util.Log.d(
                    "AdSkip",
                    "guard shell-surface pkg=systemui cls=$className 用户切页，清空来源"
                )
                reset()
                lastRealPkg = pkg
            }
            return
        }

        // 负一屏 / 控制中心插件 / 全局搜索 = 「用户在找 App 的地方」。
        //
        // 必须和桌面同样处理（reset 清空来源），不能只当成透明层：
        // 用户从负一屏点开拼多多，和从桌面点开拼多多是同一件事，
        // 上一个 App 的上下文早就失效了。
        //
        // **这是 v1.3.8 修的那个「拼多多/美团反复被拦」的根因**：
        // 这批包在扫描链的 NEVER_SCAN 里有，但判定链读不到（第四次的同类错误），
        // 于是负一屏成了「冷启动 + 从未进正片」的完美假来源，
        // 用户每点一次就被弹回一次，而且拦完还会把自己重新武装成「仍在开屏」，
        // 一路自激成日志里那种 5 连拦。
        if (AppLists.isShell(pkg)) {
            android.util.Log.d("AdSkip", "guard skip pkg=$pkg 系统外壳（桌面/负一屏/搜索），清空来源")
            reset()
            lastRealPkg = pkg
            return
        }

        // 系统安装器 / 权限弹窗 / 分享面板 / 文件选择器：当透明层。
        //
        // 既不判它、也不把它记成来源。用户点开一个 APK、同意一次权限、
        // 选一个保存位置，都是明确意图，被弹回去轻则操作丢失、重则安装中断。
        //
        // 必须放在 `lastRealPkg = pkg` 之前：让安装器「不存在」，
        // 于是从安装器回到 MT 管理器时 pkg 等于原值，走下面的「同一应用内切换」，
        // 连一次判定都不会发生。
        if (AppLists.isSystemUi(pkg)) {
            android.util.Log.d(
                "AdSkip",
                "guard skip pkg=$pkg 系统 UI 容器（安装器/权限/分享/选文件），不参与跳转判定"
            )
            return
        }

        // 同一个 App 内部切 Activity 通常不是跳转；唯一例外是首帧入口未知，
        // 现在等到了真实 Activity，需要用最初保存的来源上下文补判。
        val packageChanged = pkg != lastRealPkg
        lastRealPkg = pkg
        val pending = pendingEntry
        val resolvingEntry = !packageChanged && pending != null &&
            pending.context.destPkg == pkg && now >= pending.createdAt &&
            now - pending.createdAt <= ENTRY_RESOLVE_MS && !className.isNullOrBlank()
        if (packageChanged) pendingEntry = null
        if (!packageChanged && !resolvingEntry) {
            if (pending != null && pending.context.destPkg == pkg &&
                now - pending.createdAt > ENTRY_RESOLVE_MS
            ) {
                pendingEntry = null
                android.util.Log.d("AdSkip", "guard entry-timeout pkg=$pkg 入口超过补判窗口，保持放行")
            }
            android.util.Log.d(
                "AdSkip",
                "guard skip pkg=$pkg 同一应用内切换，不参与跳转判定"
            )
            return
        }
        val changed = true

        // ---- 回访：刚拦完又自己回来了？----
        //
        // 这不是判定依据，是**度量**。判定链给出的是一组条件（来源冷启动、
        // 没进正片、落地很快……），它们是推断；而「用户被弹回去之后 10 秒内
        // 又点开同一个 App」是事实。两者对不上时，错的一定是推断。
        //
        // 三个用途：日志里直接说清是哪一次拦错了；影子模式靠它算误拦率；
        // v1.4.0 拿它当 (来源, 目的地) 配对的熔断信号。
        //
        // 自家 relaunch 必须排除——三级兜底第 2 级会把来源 App 拉回前台，
        // 那不是「用户回访」，那是拦截成功。
        val selfBack = restoringPkg == pkg && now - restoringAt < RESTORE_TTL_MS
        val revisit = InterceptLedger.noteForeground(pkg, now, selfBack)
        if (revisit != null) {
            val sec = ((now - revisit.at) / 1000).coerceAtLeast(0)
            android.util.Log.d(
                "AdSkip",
                "guard revisit pkg=$pkg after=${now - revisit.at}ms origin=${revisit.origin}"
            )
            SkipLog.add(
                "拦截后 ${sec}s 又回到 ${pkg.substringAfterLast('.')}，" +
                    "可能拦错了（来源 ${revisit.origin ?: "未知"}）"
            )
        }

        // ---- 多窗口 / 小窗：两块界面同时可见 ----
        //
        // 小窗里看小说、分屏看视频时，前台包名会在两个 App 之间反复横跳，
        // 每次都会被算成「换了 App」。这时如果继续判定，就会出现
        // 「小窗里的番茄小说从书页被打回书架」这种事故
        // （用户正在看的内容连同阅读进度一起消失）。
        //
        // 所以检测到 A→B→A 的往返就整体退出判定，什么都不动。
        // 漏拦的代价是广告多显示两秒，误拦的代价是用户正在看的内容没了。
        if (packageChanged) {
            flipHistory.addLast(GuardDecision.ForegroundSample(pkg, now))
            while (flipHistory.size > 8) flipHistory.removeFirst()
        }
        if (GuardDecision.isMultiWindow(flipHistory.toList(), now)) {
            if (now - lastMultiWindowLogAt > 3_000L) {
                lastMultiWindowLogAt = now
                android.util.Log.d("AdSkip", "guard multi-window pkg=$pkg 多窗口/小窗，跳过判定")
                SkipLog.add("多窗口/小窗：不参与跳转判定")
            }
            return
        }

        // ---- 拦截后弹回来源 App：重新武装成冷启动 ----
        //
        // 三级兜底会把用户重新拉回来源 App，那是一次全新的冷启动，
        // 开屏广告会重播一遍。这时候如果还按「不是冷启动」来判，
        // 紧接着的第二次摇一摇就漏拦了。
        var effectiveCold = cold
        var forceWatched = false
        val restoring = restoringPkg
        if (restoring != null && restoring == pkg && now - restoringAt < RESTORE_TTL_MS) {
            restoringPkg = null
            effectiveCold = true
            forceWatched = true
            android.util.Log.d("AdSkip", "guard restore pkg=$pkg 重新按冷启动处理")
        }

        // ---- 判定用「上一段来源」的快照 ----
        //
        // 旧代码在这里犯了一个更隐蔽的错：先更新 origin，再拿 origin 判定，
        // 于是 origin 变成了目的地自己，dt 永远算成 -1。
        // 正确顺序是：快照 → 判定 → 再把来源换成当前前台。
        val saved = if (resolvingEntry) pending?.context else null
        val origin = saved?.originPkg ?: originPkg
        val originAtSnapshot = if (saved != null) now - saved.dtMs else originAt
        val originColdSnapshot = saved?.originCold ?: originCold
        val originSettledSnapshot = saved?.originSettled ?: originSettled
        val originWatchedSnapshot = saved?.originShowingSplash ?: originWatched

        val isStore = isStore(pkg)
        val isBrowser = AppLists.isBrowser(pkg)
        val isLanding = AppLists.isAdLanding(pkg)
        val isContent = AppLists.isContentApp(pkg)
        val isCustom = isInUserBlocklist(pkg)
        val destIsUserDriven = pkg in AppLists.USER_DRIVEN

        val dt = saved?.dtMs ?: if (origin != null && origin != pkg) now - originAtSnapshot else -1L

        // 用户输入：只有「刚才就是在来源里点的」才算数。
        // InputTrace 是全局最后一次点击，可能属于别的 App —— 必须比包名，
        // 否则「在微信里点了一下，两秒后番茄小说的广告跳淘宝」会被放过。
        val tap = InputTrace.last()
        val inputAgo = saved?.userInputAgoMs ?: if (tap != null && origin != null && tap.pkg == origin) {
            (now - tap.at).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val adSeen = saved?.originAdSeenRecently ?:
            (origin != null && adSeenPkg == origin && now - adSeenAt <= AD_SEEN_TTL_MS)

        val anyInputAgo = saved?.anyUserInputAgoMs ?:
            if (tap != null) (now - tap.at).coerceAtLeast(0L) else Long.MAX_VALUE
        val anyInputTrusted = saved?.anyUserInputTrusted ?:
            (tap != null && isTrustedInputSurface(tap.pkg))

        // 三态识别：非 Activity/查询失败是 UNKNOWN，不再伪装成 launcher。
        // 轮询路径也会带 root 的 className；真正拿不到时才等待后续事件补判。
        val entry = if (destIsUserDriven) classifyEntry(service, pkg, className)
            else GuardDecision.EntryKind.LAUNCHER
        val adScheme = isKnownAdScheme(pkg, className)
        if (entry == GuardDecision.EntryKind.DEEPLINK) {
            android.util.Log.d(
                "AdSkip",
                "guard deeplink dest=$pkg cls=$className adScheme=$adScheme resolving=$resolvingEntry"
            )
        }

        val ctx = saved?.copy(
            destEntryIsDeeplink = entry == GuardDecision.EntryKind.DEEPLINK,
            destEntry = entry,
            destEntryIsAdScheme = adScheme,
            // 冷却必须按「补判这一刻」重算：暂存的快照里它是旧值，
            // 这两秒里若刚拦过别的跳转，不能拿旧值绕过冷却连按返回。
            sinceLastBackMs = if (lastBackAt > 0L) now - lastBackAt else Long.MAX_VALUE
        ) ?: GuardDecision.Context(
            destPkg = pkg,
            destChanged = changed,
            originPkg = origin,
            originCold = originColdSnapshot,
            originSettled = originSettledSnapshot,
            // 「仍在开屏阶段」= 监测过 + 一直没扫到内容页
            originShowingSplash = originWatchedSnapshot && !originSettledSnapshot,
            dtMs = dt,
            sinceLastBackMs = if (lastBackAt > 0L) now - lastBackAt else Long.MAX_VALUE,
            destIsStore = isStore,
            destIsBrowser = isBrowser,
            destIsLanding = isLanding,
            destIsContent = isContent,
            destIsCustom = isCustom,
            destIsUserDriven = destIsUserDriven,
            originIsUserDriven = origin != null && origin in AppLists.USER_DRIVEN,
            originIsAdProne = origin != null && origin in AppLists.AD_PRONE,
            originIsShell = origin != null && AppLists.isShell(origin),
            inputPkg = tap?.pkg,
            userInputAgoMs = inputAgo,
            inputFullscreen = tap?.fullscreen == true,
            originAdSeenRecently = adSeen,
            destEntryIsDeeplink = entry == GuardDecision.EntryKind.DEEPLINK,
            destEntry = entry,
            destEntryIsAdScheme = adScheme,
            anyUserInputAgoMs = anyInputAgo,
            anyUserInputFullscreen = tap?.fullscreen == true,
            anyUserInputTrusted = anyInputTrusted
        )

        val verdict = GuardDecision.decide(ctx)

        if (destIsUserDriven && entry == GuardDecision.EntryKind.UNKNOWN &&
            ctx.originIsAdProne && !ctx.originIsUserDriven && !ctx.originIsShell
        ) {
            if (pendingEntry == null) {
                SkipLog.add("入口暂未确认，等待 ${pkg.substringAfterLast('.')} 的真实页面")
            }
            pendingEntry = PendingEntry(ctx, pending?.createdAt ?: now)
            android.util.Log.d("AdSkip", "guard entry-pending pkg=$pkg cls=$className")
        } else if (entry != GuardDecision.EntryKind.UNKNOWN) {
            pendingEntry = null
        }

        // ---- 判定结束，把「来源」换成当前前台 App ----
        //
        // 无论这次切换是拦还是放，来源都要更新——用户此刻就在这个 App 里。
        // 新来源的状态全部重置：冷不冷启动由 service 给，
        // 「已进正片」「监测过」都要重新积累。
        originPkg = pkg
        originAt = now
        originCold = effectiveCold
        originSettled = false
        // 被弹回来的来源 App 此刻正在重播开屏，直接算「仍在开屏期」。
        originWatched = forceWatched

        // 无论拦不拦都留一条日志：用户反馈「莫名其妙弹回去了」时，
        // 这一行就是唯一能说清原因的证据。
        android.util.Log.d(
            "AdSkip",
            "guard pkg=$pkg store=$isStore browser=$isBrowser landing=$isLanding " +
                "content=$isContent custom=$isCustom userDriven=$destIsUserDriven " +
                "origin=$origin dt=${dt}ms cold=$originColdSnapshot settled=$originSettledSnapshot " +
                "watched=$originWatchedSnapshot -> ${verdict.action} ${verdict.reason}"
        )

        // 结构化的一行：字段固定、顺序固定，方便脚本统计「影子模式一周里
        // 有多少次 would_back」。旧的 `guard pkg=` 行格式不动，
        // `test_guard.sh` 依赖它。
        val mode = GuardDecision.modeOf(Prefs.guardShadow, Prefs.guardMode)
        android.util.Log.d(
            "AdSkip",
            "guard ctx dest=$pkg origin=$origin dt=${dt} cold=$originColdSnapshot " +
                "splash=${originWatchedSnapshot && !originSettledSnapshot} " +
                "settled=$originSettledSnapshot watched=$originWatchedSnapshot " +
                "adfp=$adSeen input=$inputAgo anyInput=$anyInputAgo trusted=$anyInputTrusted " +
                "entry=$entry adScheme=$adScheme tier=${verdict.tier} " +
                "mode=${mode.name.lowercase()} -> ${verdict.action}"
        )

        when (GuardDecision.disposition(verdict, mode)) {
            // 本来就不该拦
            GuardDecision.Disposition.NONE -> return

            // 影子模式：判定照跑，但**不动手、不记账**。
            //
            // 这里必须直接 return，绝不能往下走到熔断 / lastBackAt /
            // restoringPkg 那几行——一旦走过去，影子跑出来的就不是
            // 「现行为」，而是「现行为 + 影子污染」，拿它定阈值等于用错数据。
            GuardDecision.Disposition.SHADOW -> {
                SkipLog.add(
                    "【影子】本会拦截 ${pkg.substringAfterLast('.')}：${verdict.reason}"
                )
                return
            }

            // 严格档 + 证据弱：保留用户的操作，只告诉一声。
            //
            // 不能静默——「什么都没发生」和「软件坏了」在用户眼里是同一件事。
            GuardDecision.Disposition.NOTICE_ONLY -> {
                android.util.Log.d("AdSkip", "guard notice-only dest=$pkg tier=${verdict.tier}")
                SkipLog.add(
                    "严格档：疑似广告跳转 ${pkg.substringAfterLast('.')}，已保留（${verdict.reason}）"
                )
                GuardNotice.showSkipped(service, pkg, origin, verdict.reason)
                return
            }

            GuardDecision.Disposition.ACT -> Unit
        }

        // ---- 熔断：同一个目的地短时间内被反复拦 = 用户真的想进去 ----
        //
        // 这一层是「什么都没算到」时的最后一道保险：各 ROM 的负一屏、
        // 桌面小组件、语音助手、车机投屏……总有判定链覆盖不到的入口。
        // 判到错的时候，用户的表现就是「点一次弹回一次」，越点越火。
        //
        // 与其逐个案补名单，不如承认「连续三次就是用户意图」。
        // 漏拦的代价是广告多显示 5 分钟，误拦的代价是用户打不开 App。
        // 配对熔断：这一对 (来源, 目的地) 用户撤销过，或者撤销了两次以上。
        // 它比「连拦三次」更硬——那是推断，这是用户亲口说的。
        if (pairLedger.isMuted(origin, pkg, now)) {
            android.util.Log.d(
                "AdSkip",
                "guard pair-muted origin=$origin dest=$pkg 剩 ${pairLedger.muteLeftMs(origin, pkg, now) / 1000}s，放行"
            )
            return
        }
        if (repeatGuard.isMuted(pkg, now)) {
            android.util.Log.d(
                "AdSkip",
                "guard muted pkg=$pkg 熔断中，剩 ${repeatGuard.muteLeftMs(pkg, now) / 1000}s，放行"
            )
            return
        }
        if (repeatGuard.noteBack(pkg, now)) {
            android.util.Log.d("AdSkip", "guard mute pkg=$pkg 达到 ${GuardDecision.REPEAT_THRESHOLD} 次，开始熔断")
            SkipLog.add(
                "不再拦截 ${pkg.substringAfterLast('.')}：" +
                    "1 分钟内被拦了 ${GuardDecision.REPEAT_THRESHOLD} 次，判定你确实想进去" +
                    "（${GuardDecision.REPEAT_MUTE_MS / 60_000} 分钟内放行）"
            )
            return
        }

        lastBackAt = now
        // 记下要弹回哪个 App：等它回到前台时重新按冷启动 + 开屏期处理。
        if (origin != null) {
            restoringPkg = origin
            restoringAt = now
        }
        // 不要在这里直接 performGlobalAction：落地页此刻多半还在冷启动，
        // 返回键会被它的欢迎页吃掉（淘宝实测连按两次都没反应）。
        // 交给 service 做三级兜底：返回 → 拉起原 App → 回桌面。
        service.backOffLanding(pkg, origin)
        // 只记「真的动了手」的那几次。影子模式走不到这里。
        InterceptLedger.record(pkg, origin, now)
        pairLedger.noteIntercept(origin, pkg, now)
        SkipLog.add("拦截跳转 ${pkg.substringAfterLast('.')}：${verdict.reason}")
        // 给用户一个出口：判错了可以点「撤销」，比再点一次 App 有用。
        GuardNotice.show(service, pkg, origin, verdict.reason)
    }

    /**
     * 用户点了「撤销」：这个目的地一段时间内不再拦。
     *
     * 为什么不复用 [repeatGuard] 的阈值逻辑：那是「连拦三次」的推断，
     * 而撤销是用户**明确表态**。两者长度差一个量级（5 分钟 vs 30 分钟），
     * 混在一起会让「撤销」看起来没生效。
     */
    @Synchronized
    fun muteFor(origin: String?, pkg: String, durationMs: Long) {
        val now = SystemClock.uptimeMillis()
        repeatGuard.mute(pkg, now, durationMs)
        // 配对账本自己算时长：同一对第二次撤销会升级到 24 小时。
        val tripped = pairLedger.noteUndo(origin, pkg, now)
        android.util.Log.d(
            "AdSkip",
            "guard undo-mute origin=$origin pkg=$pkg duration=${durationMs / 1000}s pairTripped=$tripped"
        )
        if (tripped) {
            val left = pairLedger.muteLeftMs(origin, pkg, now) / 60_000
            SkipLog.add(
                "这一对（${origin?.substringAfterLast('.') ?: "未知"} → ${pkg.substringAfterLast('.')}）" +
                    "已连续被撤销，${left} 分钟内不再拦"
            )
        }
    }

    /**
     * 扫描器在来源 App 上看到了「正常内容页」。
     *
     * 判据来自 SplashScanner 的 contentPage：有可滚动列表 / 可点元素多 /
     * 底部有首页·推荐·我的这类频道栏 / 文字密集。开屏广告页不满足这些条件，
     * 所以「contentPage 出现过」等价于「开屏广告已经结束，App 进入正片」。
     *
     * 为什么要它：test_guard.sh 的场景 D（打开 App 用 5 秒再跳淘宝）原来会被
     * 误判成广告按返回。日志里 dt=5350ms、cold=true，和真实摇一摇的时序
     * 完全重叠，只靠时间窗分不开；但那时屏幕上已经扫到 526 个节点的课表页，
     * 有了这个信号就能放过。
     *
     * 只对同一个来源 App 生效：换 App 时会话已经重置，旧标记不能挪用。
     */
    @Synchronized
    fun noteContentPage(pkg: String) {
        if (pkg != originPkg) return
        if (originSettled) return
        originSettled = true
        android.util.Log.d("AdSkip", "guard note content page pkg=$pkg")
    }

    /**
     * 来源 App 的开屏监测开始了。
     *
     * 只有真正起了监测窗口的 App 才会被标上「被监测过」。
     * 这条信号是「来源仍在开屏阶段」的**唯一依据**——
     * 没有它就只能靠时间猜，而时间猜不出来（摇一摇落地是 5 秒，
     * 用户自己点商品卡也是 5 秒，两个场景的时间窗完全重叠）。
     */
    @Synchronized
    fun noteSplashStarted(pkg: String) {
        if (pkg != originPkg) return
        originWatched = true
        android.util.Log.d("AdSkip", "guard watch started pkg=$pkg")
    }

    /**
     * 来源 App 的开屏期正常结束了。
     *
     * 两种结束方式：跳过了广告，或者压根没有广告但监测窗口走完。
     *
     * 注意这里**不**清掉「被监测过」标记——监测窗口结束不等于用户
     * 已经进入正片，只有扫到内容页才算（见 noteContentPage）。
     * 摇一摇广告落地时源 App 的监测窗口多半已经结束，但广告确实还在播，
     * 这时仍要能识别出「来源还停在开屏阶段」。
     */
    @Synchronized
    fun noteSplashEnded(pkg: String) {
        if (pkg != originPkg) return
        android.util.Log.d("AdSkip", "guard watch ended pkg=$pkg")
    }

    /**
     * 扫描器在 [pkg] 的界面上看到了广告指纹。
     *
     * 只记 8 秒：摇一摇广告从渲染到落地最慢约 8 秒（见 WINDOW_LANDING_SPLASH_MS），
     * 超过这个时长再拿它当证据就已经和本次跳转无关了。
     *
     * 为什么必须比包名：扫描线程可能滞后，扫的是上一个 App 的树。
     */
    @Synchronized
    fun noteAdSeen(pkg: String) {
        if (pkg.isEmpty()) return
        adSeenPkg = pkg
        adSeenAt = SystemClock.uptimeMillis()
        android.util.Log.d("AdSkip", "guard adfp pkg=$pkg")
    }

    /**
     * 这个包里最近 8 秒是否看到过广告指纹。
     *
     * 给 v1.5 的摇一摇前置用：传感器只负责「摇了」，指纹负责
     * 「屏幕上是广告」。两个都成立才动手，否则走路晃两下就会把
     * 用户正在看的页面点掉。
     */
    @Synchronized
    fun adSeenRecent(pkg: String, now: Long): Boolean =
        adSeenPkg == pkg && now - adSeenAt <= AD_SEEN_TTL_MS

    @Synchronized
    fun reset() {
        originPkg = null
        originAt = 0L
        originCold = false
        originSettled = false
        originWatched = false
        // lastBackAt **不**清零：回一次桌面不该把「防连按」的冷却也一起清掉，
        // 否则用户回桌面再被广告弹一次，返回键就会连着按下去。
        lastRealPkg = null
        restoringPkg = null
        restoringAt = 0L
        // 回到桌面 = 已经离开多窗口/小窗，历史清零，否则下次打开 App
        // 会被上一轮的往返记录误判成「还在多窗口里」而漏拦开屏广告。
        flipHistory.clear()
        lastMultiWindowLogAt = 0L
        // 桌面上的点击与广告指纹都不属于任何「来源」，留在手里只会
        // 在下一次判定里冒充证据。
        InputTrace.clear()
        adSeenPkg = null
        adSeenAt = 0L
    }

    private fun isStore(pkg: String): Boolean = AppLists.isStore(pkg)

    private fun isInUserBlocklist(pkg: String): Boolean =
        AppLists.isUserBlocked(pkg, blockedList())

    private fun blockedList(): List<String> {
        val raw = Prefs.guardBlocklist
        if (raw != cachedRaw) {
            cachedRaw = raw
            cachedList = raw
                .split('\n', ',', ';', ' ')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }
        return cachedList
    }

    private fun launcherOf(ctx: Context): String? {
        launcherPkg?.let { return it }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching { ctx.packageManager.resolveActivity(intent, 0) }.getOrNull()
        launcherPkg = resolved?.activityInfo?.packageName
        return launcherPkg
    }
}
