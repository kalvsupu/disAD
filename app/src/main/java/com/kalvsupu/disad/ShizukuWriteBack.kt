package com.kalvsupu.disad

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku 写回：当系统把 disAD 的无障碍服务从「已启用无障碍服务」列表里划掉时，
 * 通过 Shizuku（adb 级权限，用户自行安装并手动启动）执行 settings 命令把它加回来。
 *
 * 说明：
 * · 本 App 不附带、不静默安装 Shizuku 本体；只在界面里给出 GitHub 下载链接，
 *   需要用户自己安装 Shizuku 并启动服务、授权 disAD 后才会生效。
 * · 写回做两件事：把 disAD 自己补进 enabled_accessibility_services（保留列表里其它服务原样不动），
 *   并把无障碍总开关 accessibility_enabled 置 1。用户开启自动写回即表示允许在无障碍被关时恢复它。
 * · 成功与否以「重新读取系统状态」为准，不看 shell 退出码。
 * · 并发/冷却/失败退避/频率限制在 [WriteBackGuard]（纯逻辑可单测）。
 */
object ShizukuWriteBack {
    /** Shizuku 官方仓库 / 下载页（界面里展示给用户的链接，本 App 不分发其本体） */
    const val SHIZUKU_REPO = "https://github.com/RikkaApps/Shizuku"
    const val SHIZUKU_RELEASES = "https://github.com/RikkaApps/Shizuku/releases/latest"

    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** 写回后重新读取系统状态的等待参数 */
    private const val REREAD_INTERVAL_MS = 250L
    private const val REREAD_TIMEOUT_MS = 4_000L

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "disad-shizuku").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val guard = WriteBackGuard()
    private val listenersAdded = AtomicBoolean(false)

    @Volatile
    private var appCtx: Context? = null

    data class Result(val ok: Boolean, val message: String)

    /** 注册 Shizuku 连接 / 授权结果监听（只记诊断日志，不影响主流程） */
    fun init(ctx: Context? = null) {
        if (ctx != null) appCtx = ctx.applicationContext
        if (!listenersAdded.compareAndSet(false, true)) return
        try {
            Shizuku.addBinderReceivedListenerSticky {
                try {
                    Diagnostics.info("shizuku", "Shizuku binder 已连接（服务已启动）")
                } catch (_: Throwable) {
                }
                // 如果启动时 Shizuku 还没就绪，现在可以让无障碍监听重新评估启动恢复
                appCtx?.let {
                    try {
                        A11yStateMonitor.checkNow(it, "Shizuku 已连接")
                    } catch (_: Throwable) {
                    }
                }
            }
            Shizuku.addBinderDeadListener {
                try {
                    Diagnostics.info("shizuku", "Shizuku binder 已断开（服务退出）")
                } catch (_: Throwable) {
                }
            }
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                try {
                    Diagnostics.info(
                        "shizuku",
                        "Shizuku 授权结果：requestCode=$requestCode grantResult=$grantResult" +
                            "（0=已授权 ${PackageManager.PERMISSION_GRANTED}，-1=拒绝）"
                    )
                } catch (_: Throwable) {
                }
                appCtx?.let {
                    try {
                        A11yStateMonitor.checkNow(it, "Shizuku 授权结果")
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun isInstalled(ctx: Context): Boolean = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun isAuthorized(): Boolean = try {
        isBinderAlive() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    /** 简短状态（放进诊断快照用；绝不写日志，避免递归） */
    fun statusShort(ctx: Context): String = when {
        !isInstalled(ctx) -> "未安装"
        !isBinderAlive() -> "已安装但服务未运行"
        !isAuthorized() -> "服务已运行但未授权"
        else -> "已授权可用"
    }

    fun statusText(ctx: Context): String = when (statusShort(ctx)) {
        "未安装" -> "未安装 Shizuku（本 App 不附带；请从 GitHub 下载：$SHIZUKU_RELEASES）"
        "已安装但服务未运行" -> "已安装 Shizuku，但服务未启动（请先按 Shizuku 的说明启动服务）"
        "服务已运行但未授权" -> "Shizuku 服务已运行，但尚未授权 disAD（点下方「请求 Shizuku 授权」）"
        else -> "Shizuku 已就绪，可用于写回无障碍设置"
    }

    /** 请求 Shizuku 授权（会弹出 Shizuku 的授权对话框） */
    fun requestPermission() {
        try {
            Shizuku.requestPermission(0)
        } catch (t: Throwable) {
            try {
                Diagnostics.error("shizuku", "请求 Shizuku 授权失败：${t.message}", t)
            } catch (_: Throwable) {
            }
        }
    }

    private fun prerequisites(ctx: Context): String? {
        val installed = isInstalled(ctx)
        val alive = installed && isBinderAlive()
        val authorized = alive && isAuthorized()
        return ShizukuWriteBackRules.prerequisiteError(installed, alive, authorized)
    }

    private fun stateSnapshot(ctx: Context): String =
        "已列出=${Diagnostics.enabledA11yListed(ctx)} 总开关=${Diagnostics.a11yGlobalEnabled(ctx)} " +
            "服务运行=${SkipAdAccessibilityService.running} 已启用数=${Diagnostics.enabledA11yCount(ctx)}"

    /**
     * 写回无障碍开关。
     * @param auto true=系统状态丢失时自动触发（受开关、并发、冷却、退避、频率限制约束）；
     *             false=用户手动点击（只受并发限制）
     */
    fun writeBack(ctx: Context, reason: String, auto: Boolean, onResult: ((Result) -> Unit)? = null) {
        val app = ctx.applicationContext
        fun reply(r: Result) {
            onResult?.let { callback -> main.post { callback(r) } }
        }

        if (auto && !Prefs.shizukuWriteBack(app)) {
            Diagnostics.info("shizuku", "自动写回开关未开，跳过（触发原因：$reason）")
            reply(Result(false, "自动写回开关未开"))
            return
        }
        val pre = prerequisites(app)
        if (pre != null) {
            Diagnostics.info("shizuku", "写回跳过（触发原因：$reason，auto=$auto）：$pre")
            reply(Result(false, pre))
            return
        }
        val now = System.currentTimeMillis()
        when (val gate = guard.tryStart(now, auto)) {
            is WriteBackGuard.Gate.Deny -> {
                Diagnostics.info("shizuku", "写回跳过（触发原因：$reason，auto=$auto）：${gate.message}")
                reply(Result(false, gate.message))
                return
            }
            WriteBackGuard.Gate.Allow -> {
            }
        }

        try {
            Diagnostics.info(
                "shizuku",
                "开始写回（触发原因：$reason，auto=$auto）执行前[${stateSnapshot(app)}]"
            )
        } catch (_: Throwable) {
        }

        io.execute {
            var r = Result(false, "未执行")
            try {
                r = doWriteBack(app, reason, auto)
            } catch (t: Throwable) {
                try {
                    Diagnostics.error("shizuku", "写回异常（$reason）：${t.message}", t)
                } catch (_: Throwable) {
                }
                r = Result(false, "写回异常：${t.message}")
            }
            guard.finish(System.currentTimeMillis(), auto, r.ok)
            try {
                Diagnostics.info(
                    "shizuku",
                    "写回${if (r.ok) "成功" else "失败"}（触发原因：$reason，auto=$auto）：${r.message}；" +
                        "执行后[${stateSnapshot(app)}]"
                )
                Diagnostics.logSnapshot(app, "Shizuku 写回后")
            } catch (_: Throwable) {
            }
            reply(r)
        }
    }

    private fun doWriteBack(ctx: Context, reason: String, auto: Boolean): Result {
        prerequisites(ctx)?.let { return Result(false, it) }

        val expected = ComponentName(ctx, SkipAdAccessibilityService::class.java)
        val beforeListed = Diagnostics.enabledA11yListed(ctx)
        val beforeGlobal = Diagnostics.a11yGlobalEnabled(ctx)
        val beforeRunning = SkipAdAccessibilityService.running
        val beforeText = "已列出=$beforeListed 总开关=$beforeGlobal 服务运行=$beforeRunning " +
            "已启用数=${Diagnostics.enabledA11yCount(ctx)}"
        if (beforeListed && beforeGlobal) {
            return Result(true, "无需写回：本服务已在系统已启用列表中且总开关为开；执行前[$beforeText]")
        }
        val cur = try {
            Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
        } catch (_: Throwable) {
            ""
        }
        val list = cur.split(':').filter { it.isNotBlank() }.toMutableList()
        val already = list.any { ComponentName.unflattenFromString(it) == expected }
        if (!already) list.add(expected.flattenToString())
        val value = list.joinToString(":")
        val safe = value.replace("'", "'\\''")
        // 补列表同时把无障碍总开关置 1（应用重启恢复时总开关可能已被系统关掉）
        val cmd = "settings put secure enabled_accessibility_services '$safe'; " +
            "settings put secure accessibility_enabled 1"
        val (code, out) = runShell(cmd)
        // ★ 不能只看 shell 退出码：重新读取系统设置确认（轮询最多 REREAD_TIMEOUT_MS）
        var afterListed = false
        var afterGlobal = false
        var waited = 0L
        while (true) {
            afterListed = Diagnostics.enabledA11yListed(ctx)
            afterGlobal = Diagnostics.a11yGlobalEnabled(ctx)
            if (ShizukuWriteBackRules.stateRecovered(afterListed, afterGlobal)) break
            if (waited >= REREAD_TIMEOUT_MS) break
            try {
                Thread.sleep(REREAD_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            waited += REREAD_INTERVAL_MS
        }
        val afterRunning = SkipAdAccessibilityService.running
        val detail = "触发原因=$reason；执行前[$beforeText]；shell退出码=$code " +
            "输出=${out.trim().take(160)}；执行后[已列出=$afterListed 总开关=$afterGlobal " +
            "服务运行=$afterRunning 已启用数=${Diagnostics.enabledA11yCount(ctx)} 重读耗时=${waited}ms]"
        return if (ShizukuWriteBackRules.stateRecovered(afterListed, afterGlobal)) {
            Result(true, detail)
        } else {
            Result(false, "已执行命令但系统状态未恢复：$detail")
        }
    }

    /**
     * 通过 Shizuku 的 IShizukuService 以 shell 身份执行一条命令。
     * 返回值 = (退出码, 标准输出+标准错误)。
     */
    private fun runShell(cmd: String): Pair<Int, String> {
        val binder = Shizuku.getBinder() ?: return Pair(-1, "Shizuku binder 不可用")
        val service = IShizukuService.Stub.asInterface(binder)
        val rp = service.newProcess(arrayOf("sh", "-c", "$cmd 2>&1"), null, null)
        val sb = StringBuilder()
        try {
            val pfd: ParcelFileDescriptor? = rp.inputStream
            if (pfd != null) {
                ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n <= 0) break
                        sb.append(buf, 0, n)
                    }
                }
            }
        } catch (t: Throwable) {
            return Pair(-1, "读取命令输出失败：${t.message}")
        }
        val exit = try {
            rp.waitFor()
        } catch (_: Throwable) {
            -1
        }
        return Pair(exit, sb.toString())
    }
}
