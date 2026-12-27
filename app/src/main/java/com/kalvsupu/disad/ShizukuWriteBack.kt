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
import java.util.ArrayDeque
import java.util.concurrent.Executors

/**
 * Shizuku 写回：当系统把 disAD 的无障碍服务从「已启用无障碍服务」列表里划掉时，
 * 通过 Shizuku（adb 级权限，用户自行安装并手动启动）执行 settings 命令把它加回来。
 *
 * 说明：
 * · 本 App 不附带、不静默安装 Shizuku 本体；只在界面里给出 GitHub 下载链接，
 *   需要用户自己安装 Shizuku 并启动服务、授权 disAD 后才会生效。
 * · 写回只做两件事：把 disAD 自己补进 enabled_accessibility_services（保留列表里
 *   其它服务原样不动）并把 accessibility_enabled 置 1，不碰别的设置。
 * · 自动写回有速率限制（60 秒内最多 5 次，失败后冷却 30 秒），避免和系统互相拉扯。
 */
object ShizukuWriteBack {
    /** Shizuku 官方仓库 / 下载页（界面里展示给用户的链接，本 App 不分发其本体） */
    const val SHIZUKU_REPO = "https://github.com/RikkaApps/Shizuku"
    const val SHIZUKU_RELEASES = "https://github.com/RikkaApps/Shizuku/releases/latest"

    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val WINDOW_MS = 60_000L
    private const val MAX_ATTEMPTS_PER_WINDOW = 5
    private const val BACKOFF_MS = 30_000L

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "disad-shizuku").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val attempts = ArrayDeque<Long>()

    @Volatile
    private var backoffUntil = 0L

    @Volatile
    private var inFlight = false

    @Volatile
    private var listenersAdded = false

    data class Result(val ok: Boolean, val message: String)

    /** 注册 Shizuku 连接 / 授权结果监听（只记诊断日志，不影响主流程） */
    fun init() {
        if (listenersAdded) return
        listenersAdded = true
        try {
            Shizuku.addBinderReceivedListenerSticky {
                try {
                    Diagnostics.info("shizuku", "Shizuku binder 已连接（服务已启动）")
                } catch (_: Throwable) {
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

    /**
     * 写回无障碍开关。
     * @param auto true=系统状态丢失时自动触发（受开关与限速约束）；false=用户手动点击
     */
    fun writeBack(ctx: Context, reason: String, auto: Boolean, onResult: ((Result) -> Unit)? = null) {
        val app = ctx.applicationContext
        if (inFlight) {
            val r = Result(false, "已有写回任务正在执行")
            onResult?.let { main.post { it(r) } }
            return
        }
        val now = System.currentTimeMillis()
        if (auto) {
            if (!Prefs.shizukuWriteBack(app)) {
                Diagnostics.info("shizuku", "自动写回已关闭，跳过（触发原因：$reason）")
                return
            }
            if (now < backoffUntil) {
                Diagnostics.info("shizuku", "自动写回冷却中，跳过（触发原因：$reason）")
                return
            }
            synchronized(attempts) {
                while (attempts.isNotEmpty() && now - attempts.peekFirst() > WINDOW_MS) {
                    attempts.removeFirst()
                }
                if (attempts.size >= MAX_ATTEMPTS_PER_WINDOW) {
                    backoffUntil = now + BACKOFF_MS
                    Diagnostics.info(
                        "shizuku",
                        "自动写回过于频繁（60 秒内 ${attempts.size} 次），冷却 ${BACKOFF_MS / 1000} 秒"
                    )
                    return
                }
                attempts.addLast(now)
            }
        }
        inFlight = true
        io.execute {
            var r: Result
            try {
                r = doWriteBack(app, reason)
            } catch (t: Throwable) {
                try {
                    Diagnostics.error("shizuku", "写回异常：${t.message}", t)
                } catch (_: Throwable) {
                }
                r = Result(false, "写回异常：${t.message}")
            } finally {
                inFlight = false
            }
            try {
                Diagnostics.info("shizuku", "写回${if (r.ok) "成功" else "失败"}（$reason）：${r.message}")
                Diagnostics.logSnapshot(app, "Shizuku 写回后")
            } catch (_: Throwable) {
            }
            if (!r.ok && auto) backoffUntil = System.currentTimeMillis() + BACKOFF_MS
            onResult?.let { main.post { it(r) } }
        }
    }

    private fun doWriteBack(ctx: Context, reason: String): Result {
        if (!isInstalled(ctx)) return Result(false, "未安装 Shizuku")
        if (!isBinderAlive()) return Result(false, "Shizuku 服务未运行")
        if (!isAuthorized()) return Result(false, "Shizuku 未授权")

        val expected = ComponentName(ctx, SkipAdAccessibilityService::class.java)
        val beforeListed = Diagnostics.enabledA11yListed(ctx)
        val beforeGlobal = Diagnostics.a11yGlobalEnabled(ctx)
        if (beforeListed && beforeGlobal) {
            return Result(true, "无需写回：本服务已在系统已启用列表中且总开关为开")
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
        val cmd = "settings put secure enabled_accessibility_services '$safe'; " +
            "settings put secure accessibility_enabled 1; " +
            "settings get secure accessibility_enabled"
        val (code, out) = runShell(cmd)
        // 给系统一点时间把变更广播出来
        try {
            Thread.sleep(600L)
        } catch (_: InterruptedException) {
        }
        val afterListed = Diagnostics.enabledA11yListed(ctx)
        val afterGlobal = Diagnostics.a11yGlobalEnabled(ctx)
        val beforeCount = Diagnostics.enabledA11yCount(ctx)
        val detail = "执行前[已列出=$beforeListed 总开关=$beforeGlobal] " +
            "执行后[已列出=$afterListed 总开关=$afterGlobal 已启用服务数=$beforeCount] " +
            "shell退出码=$code 输出=${out.trim().take(120)}"
        return if (afterListed && afterGlobal) {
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
