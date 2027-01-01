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
 *
 * 两条线相互独立：
 *  · 诊断线：Diagnostics.noteA11yState() 自己维护快照状态，只写日志（只读系统设置），不参与恢复判断；
 *  · 自动恢复线：本对象的 [A11yRecoveryPolicy] 维护自己的基线/武装/前次状态，
 *    不会因为诊断模块先读了一次系统设置就「消费」掉状态变化，导致漏掉自动写回。
 *
 * 触发条件见 [A11yRecoveryPolicy]；写回执行、冷却、退避、重读确认由 [ShizukuWriteBack] 负责。
 */
object A11yStateMonitor {
    private const val POLL_INTERVAL_MS = 10_000L

    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var started = false
    private var pending = false

    private val policy = A11yRecoveryPolicy()
    private val policyLock = Any()

    /** 定期兜底检查（有些 ROM 设置变更广播延迟或不发） */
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
        // 首次建立基线：若自动写回已开、Shizuku 就绪且无障碍未完全启用，会触发一次启动恢复
        try {
            check(app, "监听启动基线")
        } catch (_: Throwable) {
        }
        main.removeCallbacks(pollRunnable)
        main.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    /** 立即做一次状态检查（服务连接/解绑、界面 onResume、服务运行中定时器也会调用） */
    fun checkNow(ctx: Context, where: String) {
        try {
            check(ctx.applicationContext, where)
        } catch (_: Throwable) {
        }
    }

    private fun check(ctx: Context, where: String) {
        // 1) 诊断线：只读系统设置并写诊断日志（独立状态，不参与下面的恢复决策）
        try {
            Diagnostics.noteA11yState(ctx, where)
        } catch (_: Throwable) {
        }

        // 2) 自动恢复线：读三样状态，分开判断总开关 / 已启用列表 / 服务实际运行
        val snap = A11yRecoveryPolicy.Snap(
            listed = Diagnostics.enabledA11yListed(ctx),
            global = Diagnostics.a11yGlobalEnabled(ctx),
            running = SkipAdAccessibilityService.running
        )
        val autoEnabled = Prefs.shizukuWriteBack(ctx)
        val shizukuReady = ShizukuWriteBack.isAuthorized()
        val decision: A11yRecoveryPolicy.Decision
        synchronized(policyLock) {
            decision = policy.step(snap, where, autoEnabled, shizukuReady)
        }
        decision.log?.let {
            try {
                Diagnostics.info("shizuku", "自动恢复判断[$where]：$it")
            } catch (_: Throwable) {
            }
        }
        if (decision.trigger) {
            val reason = decision.reason ?: "系统移除了无障碍服务（$where）"
            ShizukuWriteBack.writeBack(ctx, reason, auto = true) { r ->
                try {
                    Diagnostics.info(
                        "shizuku",
                        "自动写回回调（$where）：${if (r.ok) "成功" else "失败"} ${r.message}"
                    )
                } catch (_: Throwable) {
                }
                // 写回任务结束后马上重读一次系统状态，确认结果并更新策略内部的前次状态
                checkNow(ctx, "写回结束后")
            }
        }
    }
}
