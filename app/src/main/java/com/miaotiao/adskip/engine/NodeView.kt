package com.miaotiao.adskip.engine

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 一帧节点树里单个节点的属性快照。
 *
 * 为什么要有它：一次扫描要过好几遍树——页面统计、规则命中、启发式判断。
 * 每一遍都重新读 `text` / `contentDescription` / `viewIdResourceName` /
 * `getBoundsInScreen`，而这些全是 JNI 调用，还要为每个节点新建 Rect。
 * 弹窗扫描更夸张：每条规则的每个关键词都从 `tree.any { Matcher.hit(...) }`
 * 再读一遍。
 *
 * 现在走一遍树、每个属性只读一次，记在这里面；之后各遍直接读字段。
 * 属性读取失败（界面切换瞬间节点失效）的节点会被标成「零矩形 + 空属性」，
 * 与原来「整轮扫描中止」相比更稳，也不会被当成可见节点。
 */
class NodeView(
    val node: AccessibilityNodeInfo,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val text: CharSequence?,
    val desc: CharSequence?,
    val vid: String?,
    val clickable: Boolean,
    val scrollable: Boolean
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = width.toLong() * height.toLong()
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    /** 可见（有正面积）。与旧代码 `r.width() > 0 && r.height() > 0` 等价 */
    val visible: Boolean get() = right > left && bottom > top

    fun toRect(): Rect = Rect(left, top, right, bottom)

    companion object {
        /**
         * 把 [Access.walk] 返回的节点列表一次拍成快照。
         * 顺序与入参一致，后续按索引回查节点做点击。
         */
        fun of(tree: List<AccessibilityNodeInfo>): List<NodeView> {
            val out = ArrayList<NodeView>(tree.size)
            val r = Rect()
            for (i in tree.indices) {
                val n = tree[i]
                var left = 0
                var top = 0
                var right = 0
                var bottom = 0
                var text: CharSequence? = null
                var desc: CharSequence? = null
                var vid: String? = null
                var clickable = false
                var scrollable = false
                runCatching {
                    n.getBoundsInScreen(r)
                    left = r.left
                    top = r.top
                    right = r.right
                    bottom = r.bottom
                    text = n.text
                    desc = n.contentDescription
                    vid = n.viewIdResourceName
                    clickable = n.isClickable
                    scrollable = n.isScrollable
                }
                out.add(
                    NodeView(n, left, top, right, bottom, text, desc, vid, clickable, scrollable)
                )
            }
            return out
        }
    }
}
