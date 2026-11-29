package com.miaotiao.adskip.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.miaotiao.adskip.data.Prefs

/**
 * 「从最近任务划掉秒跳」之后，尽快把保活服务拉回来。
 *
 * 现象：划掉之后无障碍消失一会儿、进程也没了，过一阵自己恢复。原因不在秒跳——
 * 安卓的无障碍服务由系统进程（AccessibilityManagerService）持有，它绑在我们的
 * 应用进程上。进程被杀，binder 立刻断，系统得等一段时间才重新绑定；
 * 这段时间里「已开启」的开关还是开的，但没有任何服务在跑，广告自然没人跳。
 *
 * START_STICKY 已经让系统最终会把服务拉起来，但它的重试是**指数退避**的，
 * 第一轮就可能等上十几秒，用户看到的就是「消失一会儿」。这里补一个闹钟，
 * 1.5 秒后自己把进程叫回来，把那段空白尽量压短。
 *
 * 用 AlarmManager 而不是直接 startForegroundService：Android 12 起禁止后台
 * 启动前台服务，只有少数豁免场景（精确闹钟触发的广播是其中之一）。
 */
class RestartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        Prefs.init(context)
        if (!Prefs.masterEnabled) return
        Log.i(TAG, "restart after task removed")
        KeepAliveService.start(context)
    }

    companion object {
        private const val TAG = "AdSkip"
        private const val REQ = 7301

        fun schedule(ctx: Context, delayMs: Long) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = PendingIntent.getBroadcast(
                ctx,
                REQ,
                Intent(ctx, RestartReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val at = SystemClock.elapsedRealtime() + delayMs
            runCatching {
                // Android 12+ 默认不允许精确闹钟（Android 14 更是默认拒绝），
                // 没这个权限就退到 setAndAllowWhileIdle——不精确，但不需要授权。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                } else {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                }
            }.onFailure {
                Log.w(TAG, "schedule restart failed: ${it.message}")
                runCatching { am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) }
            }
        }
    }
}
