package com.kalvsupu.disad

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * 无障碍状态监听：不依赖 AccessibilityService.onUnbind()（有些 ROM 在杀服务时并不回调它），
 * 而是监听 Settings.Secure 里无障碍两个键的变更，并配合少量轮询兜底。
 * 状态只读；发生变化时写诊断日志、拍快照，并在用户开启「Shizuku 自动写回」且 Shizuku 已授权时
 * 尝试把 disAD 自己的无障碍服务写回系统设置。
 */
object A11yStateMonitor {
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    private var pending = false

    /** 定期兜底检查（有些 ROM 弹设置变更广播延迟或不发） */
    private val pollRunnable = object : Runnable {
        override fun run() {
            val ctx = appCtx ?: return
            try {
                check(ctx, "轮询")
            } catch (_: Throwable) {
            }
            main.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private var appCtx: Context? = null

    private val observer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val ctx = appCtx ?: return
            if (pending) return
            pending = true
            // 系统可能连续写多次，合并成一次检查
            main.postDelayed({
                pending = false
                try {
                    check(ctx, "设置变更")
                } catch (_: Throwable) {
                }
            }, 350L)
        }
    }

    private const val POLL_INTERVAL_MS = 10_000L

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            appCtx = app
            if (started) return
            started = true
        }
        try {
            val cr = app.contentResolver
            cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false, observer
            )
            cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false, observer
            )
        } catch (t: Throwable) {
            try {
                Diagnostics.error("a11y", "注册无障碍状态监听失败：${t.message}", t)
            } catch (_: Throwable) {
            }
        }
        // 首次只记录基线，不触发写回
        try {
            Diagnostics.noteA11yState(app, "监听启动基线")
        } catch (_: Throwable) {
        }
        main.removeCallbacks(pollRunnable)
        main.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    /** 立即做一次状态检查（服务连接/解绑、界面 onResume 时也会调用） */
    fun checkNow(ctx: Context, where: String) {
        try {
            check(ctx.applicationContext, where)
        } catch (_: Throwable) {
        }
    }

    private fun check(ctx: Context, where: String) {
        val changed = Diagnostics.noteA11yState(ctx, where)
        if (!changed) return
        // 只有「本服务被移出列表」且用户开了自动写回时才写回；
        // 若用户自己在系统设置里主动关闭（界面仍在前台），也仍然写回——这正是此功能的目的。
        val listed = Diagnostics.enabledA11yListed(ctx)
        if (!listed && Prefs.shizukuWriteBack(ctx) && ShizukuWriteBack.isAuthorized()) {
            ShizukuWriteBack.writeBack(ctx, "系统移除了无障碍服务（$where）", true)
        }
    }
}
