package com.miaotiao.adskip.data

/**
 * 跨模块共用的包名清单。
 *
 * 之所以集中到一处：浏览器名单同时被「无障碍扫描」和「防跳转」用到，
 * 两边各写一份迟早会漏。
 */
object AppLists {

    /**
     * 一个包在这套工具里的**全部身份**。
     *
     * ## 为什么要这一层
     *
     * 同一个包在这个项目里已经四次因为「两份名单各说各话、结果取决于 if 顺序」
     * 出事故：
     *
     *   1. v1.3.4 `isBlocked` 提前 return，来源链断掉；
     *   2. v1.3.4 `contentPage` 统计放在规则命中之后，闸门永久失效；
     *   3. v1.3.7 安装器被写进 [STORES]，装 APK 必被弹回；
     *   4. v1.3.8 负一屏在扫描链的排除名单里、判定链却读不到，拼多多被连拦 5 次。
     *
     * 这四次的共同点不是「包名写错了」，而是**分类散落在多处**。
     * 所以统一到 [roles] 一个入口：想知道一个包是什么，只问它。
     *
     * ## 允许重叠，但互斥靠断言
     *
     * 一个包可以同时是「内容 App」和「广告高发来源」（抖音就是），
     * 所以 [roles] 返回的是集合。但有几组**语义上互斥**，出现交集一定是写错了：
     *
     *   · [SHELL] ∩ [SYSTEM_UI] —— 桌面（清空来源）≠ 透明层（保留来源）
     *   · [SYSTEM_UI] ∩ [STORE]  —— 安装器 ≠ 商店（第 3 次事故）
     *   · [SHELL] ∩ [STORE]      —— 找 App 的地方 ≠ 要去的目的地
     *
     * 这三条由 `AppListsTest` 断言，不靠代码里的 if 顺序。
     */
    enum class AppRole {
        /** 系统外壳：桌面 / 负一屏 / 控制中心插件 / 语音助手 */
        SHELL,

        /** 系统 UI 容器：安装器 / 权限弹窗 / 分享面板 / 文件选择器 / 设置 */
        SYSTEM_UI,

        /** 浏览器 */
        BROWSER,

        /** 应用商店（唯一「不限来源」的拦截目标） */
        STORE,

        /** 电商类广告落地页 */
        LANDING,

        /** 内容型 App（用户点进去就是想看） */
        CONTENT,

        /** 用户主动打开的 App（微信 / QQ / 支付宝…） */
        USER_DRIVEN,

        /** 广告跳转高发的来源 */
        AD_PRONE,

        /** 无开屏广告、界面全是通用控件的系统进程（相册 / 媒体编辑 / 设置存储…） */
        INERT
    }

    /**
     * 浏览器。
     *
     * 这类 App 里从来不会有开屏广告，但界面上全是「关闭 ×」「新建标签页 +」这种
     * 通用控件——扫描器一旦把标签页/加页界面当成开屏页，就会把用户的标签页关掉、
     * 或者一直新建空白页（截图里那个 about:blank 就是这么来的）。
     * 直接整体排除，收益远大于损失。
     */
    val BROWSERS = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.android.browser",
        "com.miui.browser",
        "com.tencent.mtt",
        "com.tencent.mtt.x86",
        "com.UCMobile",
        "com.UCMobile.intl",
        "com.quark.browser",
        "com.quark.browser.lite",
        "com.baidu.searchbox",
        "com.baidu.searchbox.lite",
        "com.heytap.browser",
        "com.vivo.browser",
        "com.huawei.browser",
        "com.sec.android.app.sbrowser",
        "com.microsoft.emmx",
        "org.mozilla.firefox",
        "com.opera.browser",
        "com.qihoo.browser",
        "com.sohu.sohuvideo.browser",
        "com.Android.browser"
    )

    /** 名字里带这些片段的，基本可以断定是浏览器 */
    private val BROWSER_HINTS = listOf(
        "browser", ".mtt", "chrome", "quark", "ucmobile", "firefox", "opera"
    )

    fun isBrowser(pkg: String): Boolean {
        if (pkg in BROWSERS) return true
        // ignoreCase 查找，不再每个事件都 pkg.lowercase() 造一个新字符串
        return BROWSER_HINTS.any { pkg.contains(it, ignoreCase = true) }
    }

    /** pkg 是不是 base 的子包（等价于 pkg.startsWith("$base.")，且不分配字符串） */
    private fun inPkgPrefix(pkg: String, base: String): Boolean =
        pkg.length > base.length && pkg[base.length] == '.' && pkg.startsWith(base)

    /**
     * 应用商店。
     *
     * 正常用户不会在 App 刚起来的几秒里主动去应用商店，所以从任何来源
     * 跳进商店都高度可疑，误触概率极高，是唯一可以「不限来源」的拦截目标。
     */
    val STORES = setOf(
        "com.android.vending",
        "com.xiaomi.market",
        "com.huawei.appmarket",
        "com.hihonor.appmarket", // 荣耀独立后的商店，不同包名
        "com.heytap.market",
        "com.oppo.market",
        "com.bbk.appstore",
        "com.sec.android.app.samsungapps", // 三星 Galaxy Store
        "com.tencent.android.qqdownloader",
        "com.qihoo.appstore",
        "com.wandoujia.phoenix2"
        // 这里**不能**放 com.miui.packageinstaller。
        //
        // 它曾被当成「小米应用商店」写在这里，而 STORES 是唯一「不限来源」的
        // 拦截目标——于是用 MT 管理器 / 文件管理器点开一个 APK，系统安装界面
        // 一弹出来就被判成广告跳转、立刻按返回弹回去，用户装不了软件。
        //
        // 安装器和商店是两回事：商店（com.xiaomi.market）从 App 里被拉起九成是
        // 误触广告，该拦；安装器只会在用户自己点 APK 或点「更新」时出现，
        // 是明确的用户意图，永远不该拦。见 [SYSTEM_UI]。
    )

    fun isStore(pkg: String): Boolean =
        pkg in STORES || STORES.any { inPkgPrefix(pkg, it) }

    /**
     * 系统 UI 容器：安装器 / 权限弹窗 / 分享面板 / 文件选择器 / 系统设置。
     *
     * 这些都是「用户主动触发的系统页面」，两种角色都必须豁免：
     *
     *   · 作为**目的地**：绝对不能按返回。装 APK、授权限、选文件时被弹回去，
     *     轻则操作丢失，重则安装中断。
     *   · 作为**来源**：也不参与判定，否则从安装器返回 App 会被当成一次跳转。
     *
     * 为什么单独一份名单，而不是并进 [SHELL]：
     * 两者的处理方式**必须相反**。这里的是「透明层」——它盖在真实 App 上面，
     * 下面的 App 还在，所以不能清空来源上下文（否则装完 APK 回到 MT 管理器
     * 会被算成一次全新跳转）；[SHELL] 是「桌面」——用户在那里停留时，
     * 上一个 App 的上下文已经彻底失效，必须清空。
     *
     * 名单只在一个环节生效，这个项目已经因此栽过三次（v1.3.4 的 isBlocked
     * 让被拦包当不了来源、contentPage 统计放在规则命中之后、以及
     * 安装器被写进 STORES）。所以统一在这里定义，两条链共用，
     * 扫描链的 [NEVER_SCAN] 由这三份名单派生。
     *
     * 注意**不要**按 `FLAG_SYSTEM` 泛判「系统应用一律豁免」——
     * com.miui.systemAdSolution 也是系统应用，而它恰恰是最该拦的
     * （日志里它拉起应用商店那条拦截是对的）。
     */
    val SYSTEM_UI = setOf(
        // 安装器（各家 ROM 的包名都不一样，常见几家都列上）
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.oppo.packageinstaller",
        "com.vivo.packageinstaller",
        // 权限授予弹窗（Android 11+ 几乎都在 permissioncontroller 里）
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.lbe.security.miui",
        "com.miui.securitycenter",
        // 分享面板 / 文件选择器
        "com.android.intentresolver",
        "com.android.documentsui",
        "com.google.android.documentsui",
        // 系统设置
        "com.android.settings"
    )

    fun isSystemUi(pkg: String): Boolean =
        pkg in SYSTEM_UI || SYSTEM_UI.any { inPkgPrefix(pkg, it) }

    /**
     * 惰性包：不是 App、没有开屏广告、界面上却全是「关闭 / 更多 / 分享」这类
     * 通用控件——扫它只会误点，防跳转也不需要它参与。
     *
     * 这批包原先散在 `SkipAccessibilityService.NEVER_SCAN` 里，只有扫描链读得到。
     * 收进 [AppLists] 之后，[NEVER_SCAN] 由角色派生，谁都不会漏。
     *
     * 注意 `com.android.systemui` 也在这里：它是状态栏 / 导航栏 / 弹窗宿主，
     * 界面上没有可跳过的广告。但它在防跳转里是**透明层**（保留来源上下文），
     * 由 `JumpGuard` 单独处理，不走「桌面」那条清空逻辑。
     */
    val INERT = setOf(
        "com.android.systemui",
        "com.android.providers.settings",
        // 相册 / 媒体编辑：界面全是「关闭 / 更多 / 分享」，且没有开屏广告
        "com.miui.gallery",
        "com.miui.mediaeditor",
        // 密码管理器：一进去就是自动填充界面，没有任何广告位
        "com.miui.passwords",
        "com.google.android.gms.auth.api.phone"
    )

    /**
     * 系统外壳：桌面 / 负一屏 / 控制中心插件 / 全局搜索。
     *
     * 这些包**不是用户要去的目的地，而是找 App 的地方**。用户在这里点一个图标
     * 或卡片，等于说「我要打开下面那个 App」——那是最明确的用户意图，
     * 绝不能被判成「广告跳转然后弹回去」。
     *
     * ## 为什么单独一份，不并进 [SYSTEM_UI]
     *
     * 两者的处理方式不同，而且必须不同：
     *
     *   · [SYSTEM_UI]（安装器/权限弹窗）要当**透明层**——它盖在真实 App 上面，
     *     下面的 App 还在，不能清空来源上下文，否则装完 APK 回到 MT 管理器
     *     会被算成一次全新跳转。
     *   · [SHELL] 要当**桌面**——用户在这里停留时，上一个 App 的上下文
     *     已经彻底失效了（从负一屏点开拼多多，和从桌面点开拼多多没有区别）。
     *     所以它必须触发 reset()，让来源变成「未知」，判定直接放过。
     *
     * ## 这份名单是怎么来的
     *
     * 2026-11-20 用户反馈「拼多多多次拦截、美团也拦」：日志里十几次
     * `拦截跳转 pinduoduo：像广告跳转（来源 com.miui.personalassistant，
     * cold=true splash=true）`、`来源 miui.systemui.plugin，128ms`。
     *
     * 这两个包早就在扫描链的 NEVER_SCAN 里（不扫它们），但 JumpGuard 的
     * 判定链根本读不到那份名单——**同一个错误在这个项目里第四次出现**
     * （前三次见 [STORES] 和 [SYSTEM_UI] 的注释）。于是负一屏成了「来源」：
     * 它是冷启动（calcCold 对 passThrough 返回 true）、永远不会被扫到内容页
     * （所以 settled 恒为 false）、用户 1.3 秒后就点开了拼多多（dt 很短）。
     * 三个条件正好凑齐「来源还在开屏、摇一摇落地」的判据，于是每点一次
     * 弹回一次，还会把自己重新武装成「仍在开屏」（见 restoringPkg），
     * 形成自激循环。
     *
     * 名单按各家 ROM 的实际包名列，不按 `FLAG_SYSTEM` 泛判——
     * com.miui.systemAdSolution 也是系统应用，而它恰恰是最该拦的。
     */
    val SHELL = setOf(
        // 小米 / Redmi（HyperOS、MIUI）
        "com.miui.home",
        "com.miui.personalassistant", // 负一屏「智能助理」
        "miui.systemui.plugin", // 控制中心 / 通知中心的插件进程
        "com.miui.globalsearch",
        // 语音助手：「打开 XX」是最明确的用户意图。
        // 实测（2026-11-20）从小爱同学点开拼多多，它会成为跳转来源；
        // 停留不够 5 秒的话就会命中「冷启动 + 未进正片」→ 弹回。
        "com.miui.voiceassist",
        "com.huawei.vassistant",
        // 原生 / Google
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.android.quicksearchbox",
        "com.google.android.googlequicksearchbox", // 负一屏 Discover
        // 注意：com.android.systemui 不在这里。它是**透明层**（状态栏/导航栏/
        // 弹窗宿主），不该清空来源上下文，由 JumpGuard 单独 return 处理。
        // 华为 / 荣耀
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "com.huawei.intelligent", // 负一屏「智慧助手·今天」
        // OPPO / 一加 / realme
        "com.oppo.launcher",
        "com.oplus.launcher",
        "com.coloros.assistantscreen", // 负一屏「智慧助手」
        // vivo / iQOO
        "com.bbk.launcher2",
        "com.vivo.assistant", // 负一屏「Jovi」
        // 三星
        "com.sec.android.app.launcher",
        "com.samsung.android.app.spage", // 负一屏「Samsung Free」
        // 常见第三方桌面
        "com.teslacoilsw.launcher",
        "ch.deletescape.lawnchair.plah",
        "app.lawnchair",
        // 系统框架自己：日志里出现过「未找到跳过按钮：android」
        "android"
    )

    /** 负一屏/桌面的包名特征，覆盖名单里没列到的小众 ROM */
    private val SHELL_HINTS = listOf(
        "personalassistant",
        "assistantscreen",
        "quicksearchbox",
        "globalsearch",
        "systemui.plugin",
        ".spage",
        "voiceassist",
        "vassistant",
        "bixby",
        "launcher"
    )

    /**
     * 运行时发现的系统外壳：所有能处理 `CATEGORY_HOME` 的包，
     * 加上语音助手（`ACTION_ASSIST`）与应用抽屉（`ACTION_ALL_APPS`）。
     *
     * ## 为什么还要这一层
     *
     * [SHELL] 是静态名单，只能覆盖「我见过」的 ROM。而桌面进程的包名
     * 五花八门——`com.miui.home` 里根本没有 launcher 这个词，
     * `com.android.settings/.FallbackHome` 更离谱（桌面居然是设置里的一个 Activity）。
     * 靠 `SHELL_HINTS` 猜包名，遇到新 ROM 就只能等用户反馈再补一版。
     *
     * 而「谁是桌面」这个问题系统本来就有权威答案：谁能处理 HOME Intent，
     * 谁就是桌面。开机后问一次 `PackageManager`，比维护一张永远不全的名单可靠。
     *
     * ## 为什么不持久化
     *
     * 每次服务连接时重算。一次 `queryIntentActivities` 是毫秒级的本地查询，
     * 换机、装新桌面、恢复备份之后都能自动跟上，不存在「缓存过期」。
     *
     * ## 风险
     *
     * 命中它的唯一后果是 `JumpGuard` 清空来源上下文 → 判定放过。
     * 也就是说最坏情况是**少拦一次**，不会多拦。方向是安全的。
     */
    @Volatile
    private var runtimeShell: Set<String> = emptySet()

    /**
     * 刷新运行时外壳名单。由 `SkipAccessibilityService.onServiceConnected` 调用。
     *
     * 不做任何异常转义之外的处理：某些 ROM 上查询 HOME 会抛
     * `SecurityException`，那时保留空集合，退回纯静态名单。
     */
    fun loadRuntimeShell(ctx: android.content.Context) {
        val pm = ctx.packageManager
        val found = LinkedHashSet<String>()
        fun add(intent: android.content.Intent) {
            runCatching {
                pm.queryIntentActivities(intent, 0).forEach { ri ->
                    ri.activityInfo?.packageName?.let { found += it }
                }
            }
        }
        add(android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_HOME))
        add(android.content.Intent(android.content.Intent.ACTION_ASSIST))
        add(android.content.Intent("android.intent.action.ALL_APPS"))
        runtimeShell = mergeRuntimeShell(found)
        android.util.Log.i("AdSkip", "runtime shell=${runtimeShell.size} $runtimeShell")
    }

    /**
     * 从「能处理 HOME / ASSIST / ALL_APPS 的包」里挑出真正该当外壳的。
     *
     * **必须排除 [SYSTEM_UI]**：AOSP 的兜底桌面 `FallbackHome` 就住在
     * `com.android.settings` 里（实测本机枚举结果里赫然有这个包）。
     * 而设置页的语义是**透明层**——用户从 App 跳去设置授权、返回 App，
     * 来源上下文必须保留。如果被当成「桌面」reset 一次，返回时来源就成了 null，
     * 判定退化成「没有来源 App」，防跳转在授权后那几分钟里等于关掉。
     *
     * 同一个包挂在两份名单上时，结果取决于判断顺序——这个项目已经因此栽过
     * 四次（见 [STORES] / [SYSTEM_UI] 的注释）。与其靠顺序，不如在生成阶段
     * 就排除，让两份名单互斥。
     */
    fun mergeRuntimeShell(candidates: Collection<String>): Set<String> =
        candidates.filterNot { isSystemUi(it) }.toSet()

    /** 单元测试用：直接注入运行时名单，不依赖 PackageManager */
    fun setRuntimeShellForTest(pkgs: Collection<String>) {
        runtimeShell = pkgs.toSet()
    }

    /**
     * 是不是系统外壳（桌面 / 负一屏 / 控制中心插件 / 全局搜索）。
     *
     * 命中即「用户在自己找 App」，一律不参与跳转判定。
     */
    fun isShell(pkg: String): Boolean {
        if (pkg in SHELL || pkg in runtimeShell) return true
        // 前缀匹配兜住 "com.miui.home.xxx" 这类子包（不拼字符串、不 lowercase）
        if (SHELL.any { inPkgPrefix(pkg, it) }) return true
        if (runtimeShell.any { inPkgPrefix(pkg, it) }) return true
        return SHELL_HINTS.any { pkg.contains(it, ignoreCase = true) }
    }

    /**
     * 扫描链的排除名单：**由角色派生，不再单独维护**。
     *
     * 它原先写在 `SkipAccessibilityService` 里，判定链读不到——第 4 次事故
     * （负一屏当来源）就是这么来的。现在它是 [SHELL] ∪ [SYSTEM_UI] ∪ [INERT]
     * 的并集，往任何一份名单里加东西都会自动同步到这里。
     *
     * 最早为什么要排除：系统设置页里，我们自己的无障碍服务描述就写着
     * 「自动点击开屏广告的『跳过 / 关闭』按钮」，结果被自己的扫描器当成开屏按钮
     * 点了一下。这类页面本来也没有开屏广告，直接排除最省事。
     */
    val NEVER_SCAN: Set<String> = SHELL + SYSTEM_UI + INERT

    /** 角色枚举的固定副本，避免 [roles] 每次调用都克隆一遍数组 */
    private val ALL_ROLES: List<AppRole> = AppRole.values().toList()

    /**
     * 一个包的全部角色——**唯一分类入口**。
     *
     * 分类本身还是各查各的表（`isShell` / `isStore` …）：它们要处理前缀、
     * 包名特征、运行时名单，直接复用比在这里重写一遍可靠；而且这些函数
     * 每次前台事件都会被调几次，不走集合分配。
     *
     * 但「这个包是什么」这个问题的答案只有这里给得出。新增信号（输入溯源、
     * 广告指纹、档位）一律用它，不要再在别处写 `pkg in 某个集合`。
     */
    fun roles(pkg: String): Set<AppRole> {
        if (pkg.isEmpty()) return emptySet()
        val out = LinkedHashSet<AppRole>(4)
        ALL_ROLES.forEach { if (hasRole(pkg, it)) out += it }
        return out
    }

    /** 这个包是不是具备某个角色。与 [roles] 同源，不会出现两处结论不一致。 */
    fun hasRole(pkg: String, role: AppRole): Boolean {
        if (pkg.isEmpty()) return false
        return when (role) {
            AppRole.SHELL -> isShell(pkg)
            AppRole.SYSTEM_UI -> isSystemUi(pkg)
            AppRole.BROWSER -> isBrowser(pkg)
            AppRole.STORE -> isStore(pkg)
            AppRole.LANDING -> isAdLanding(pkg)
            AppRole.CONTENT -> isContentApp(pkg)
            AppRole.USER_DRIVEN -> pkg in USER_DRIVEN
            AppRole.AD_PRONE -> pkg in AD_PRONE
            AppRole.INERT -> pkg in INERT || INERT.any { inPkgPrefix(pkg, it) }
        }
    }

    /**
     * 用户在设置里手填的「额外拦截名单」。
     *
     * 这不是分类，是**用户配置**——所以它不参与 [roles]。但解析规则要和
     * 「包名 + 子包」一致，放在这里是为了让「哪些包算命中」只有一种写法。
     */
    fun isUserBlocked(pkg: String, list: Collection<String>): Boolean =
        list.any { pkg == it || inPkgPrefix(pkg, it) }

    /**
     * 「用户自己点开的 App」。
     *
     * 这份名单是**双向豁免**：
     *
     *   · 作为**来源**：微信 / QQ 里点小程序、点分享链接、点公众号文章，
     *     一跳外部就自动返回，用户会觉得这软件疯了。
     *   · 作为**目的地**：NFC 唤起支付宝、手表弹窗打开淘宝、微信里点开
     *     一个 App——这些都是用户自己的意图，再怎么像广告也不能弹回。
     *
     * v1.3.4 的教训：旧代码里这份名单只当成「来源豁免」，而且判断排在
     * 「是不是落地页」之后。于是支付宝同时出现在「落地页」和「来源豁免」
     * 两份名单里，落地页判断在前 → **NFC 一碰支付宝就被弹回去**，
     * 而那份豁免根本走不到。现在统一成一份名单，优先级最高。
     */
    val USER_DRIVEN = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.tencent.wework",
        "com.eg.android.AlipayGphone", // 支付宝：NFC / 手表 / 收款码唤起
        "com.alibaba.android.rimet", // 钉钉
        "com.ss.android.lark", // 飞书
        "com.tencent.docs", // 腾讯文档
        "com.zhiliaoapp.musically" // TikTok 国际版，同样是内容浏览场景
    )

    /**
     * 「用户自己点开的链接」这类来源，永远不该被按返回。
     *
     * 保留这个旧名字是为了不破坏别的调用点，语义已经等同于 [USER_DRIVEN]。
     */
    val NO_GUARD_ORIGIN = USER_DRIVEN

    /**
     * 广告跳转高发的来源。
     *
     * 浏览器类目的地只对这些 App 「返回」，因为这些场景里九成是误触广告；
     * 应用商店类目的地则不限来源（正常用户不会在 2 秒内自己点进商店）。
     */
    val AD_PRONE = setOf(
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.smile.gifmaker",
        "com.kuaishou.nebula",
        "com.dragon.read",
        "com.dragon.read.pad",
        "com.qidian.QDReader",
        "com.tencent.qqlive",
        "com.qiyi.video",
        "com.youku.phone",
        "tv.danmaku.bili",
        "com.xingin.xhs",
        "com.sina.weibo",
        "com.zhihu.android",
        "com.taobao.taobao",
        "com.xunmeng.pinduoduo",
        "com.jingdong.app.mall",
        "com.sankuai.meituan",
        "com.netease.cloudmusic",
        "com.gotokeep.keep"
    )

    /**
     * 「广告落地页」：**电商类**。
     *
     * 判据和商店不同。商店可以「任何来源、几秒内」无条件返回，因为正常人不会
     * 在 App 刚起来的 5 秒里主动去应用商店；但电商 App 用户是会自己点的
     * （详情页里的商品卡、推广位），所以这类只在
     * 「来源 App 是刚从桌面打开、还没怎么用」时才按返回——那正是摇一摇广告
     * 和误触落地的唯一形态。见 JumpGuard 里的 originCold。
     *
     * 加这一组的直接原因：WakeUp 课程表的开屏是穿山甲「摇一摇」广告，
     * 摇一下直接拉起电商/商店，无障碍服务看不到传感器事件，只能落地后补救。
     */
    val AD_LANDING = setOf(
        "com.taobao.taobao",
        "com.tmall.wireless",
        "com.jingdong.app.mall",
        "com.jingdong.pdj",
        "com.xunmeng.pinduoduo",
        "com.achievo.vipshop",
        "com.suning.mobile.ebuy",
        "com.sankuai.meituan",
        "me.ele",
        "com.taobao.idlefish",
        "com.kaola",
        "com.alibaba.aliexpresshd",
        "com.taobao.litetao",
        "com.jd.jdlite"
    )

    /**
     * 「内容型 App」：抖音、快手、小红书、番茄小说、各家视频……
     *
     * 为什么要从 [AD_LANDING] 里拆出来：
     *
     * 旧名单把「电商落地页」和「内容 App」混在一起当同一种东西，
     * 判据却只有「来源冷启动 + 没进正片」。于是**番茄小说自己**也成了
     * 「落地页」——用户点开番茄小说的个人主页（同包切换），因为番茄在
     * 旧名单里，就被当成「跳到了广告落地页」→ 弹回。这就是那次投诉。
     *
     * 内容 App 的性质完全不同：用户点进去就是**想看**，误弹回的代价远大于
     * 漏弹回。所以这一组额外要求来源必须是广告高发 App，且时间窗更短。
     */
    val CONTENT_APPS = setOf(
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.smile.gifmaker",
        "com.kuaishou.nebula",
        "com.xingin.xhs",
        "com.phoenix.read", // 番茄免费小说
        "com.dragon.read", // 番茄小说
        "com.dragon.read.pad",
        "com.miui.video",
        "com.qiyi.video",
        "com.tencent.qqlive",
        "com.youku.phone",
        "com.sina.weibo",
        "com.zhihu.android",
        // 下面这几个原本只在 AD_PRONE（当来源用）里，没进目的地名单。
        // 后果是摇一摇广告直接拉起 B 站 / 起点读书时不会被拦——漏拦。
        "tv.danmaku.bili",
        "com.qidian.QDReader",
        "com.netease.cloudmusic",
        "com.gotokeep.keep"
    )

    /**
     * 是不是「电商类广告落地页」。
     *
     * 这里用的是**精确匹配**，不做 `pkg.startsWith("$it.")` 的前缀展开。
     * 前缀匹配会把「同一个开发者的另一个独立 App」也卷进来：
     * `com.sankuai.meituan` 前缀能命中 `com.sankuai.meituan.takeout`（美团外卖），
     * 于是用户从抖音点个美团外卖链接就会被当成广告跳走弹回去。
     * 这些条目本身都是各自独立的应用，没有需要前缀覆盖的子包。
     */
    fun isAdLanding(pkg: String): Boolean = pkg in AD_LANDING

    /** 是不是「内容型 App」（用户点进去是想看，回退代价高） */
    fun isContentApp(pkg: String): Boolean =
        pkg in CONTENT_APPS || CONTENT_APPS.any { inPkgPrefix(pkg, it) }
}
