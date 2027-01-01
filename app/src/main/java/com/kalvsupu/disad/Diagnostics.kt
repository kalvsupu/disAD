package com.kalvsupu.disad

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.kalvsupu.disad.vpn.AdBlockVpnService
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 诊断日志 v2：轻量、有界、面向「无障碍被系统关掉」排查。
 *
 * · 环形缓冲：内存里只保留最近 MAX 条且总字符数不超过上限，文件同步追加并定期裁剪，
 *   永远不会无限增长；导出时直接使用缓冲内容。
 * · 生命周期事件：服务连接 / 解绑 / 重绑 / 销毁 / 中断都在发生时立即写一条，
 *   并附带一次系统状态快照（只读）。
 * · 解绑快照：onUnbind / onDestroy 时把最近一段日志另存为 diag-unbind.log，
 *   下次解绑才覆盖 —— 解绑前后发生了什么随时可查。
 * · 状态变化：A11yStateMonitor 监听 Settings.Secure 变更与 AccessibilityManager 回调，
 *   不只依赖 onUnbind()；状态变化时记录一条并再次拍快照。
 *
 * 隐私：只记录时间、事件类型、进程/服务状态、异常堆栈、版本与机型；
 * 不记录窗口文字、屏幕内容、界面节点文字、应用内数据。
 * 只「读」Settings.Secure 的无障碍状态，本类绝不写入系统设置
 * （写回设置由 ShizukuWriteBack 在用户开启后单独完成）。
 */
object Diagnostics {
    private const val FILE_NAME = "diag.log"
    private const val UNBIND_FILE = "diag-unbind.log"
    /** 环形缓冲最多保留的条目数 */
    private const val RING_MAX_ENTRIES = 900
    /** 环形缓冲总字符上限 */
    private const val RING_MAX_CHARS = 160_000
    /** 磁盘文件超过此大小就裁剪到 KEEP 字符 */
    private const val FILE_MAX_BYTES = 240_000
    private const val FILE_KEEP_BYTES = 120_000
    private const val MAX_REPORT_EVENTS_CHARS = 260_000
    private const val UNBIND_SNAPSHOT_LINES = 400
    private const val UNBIND_REPORT_CHARS = 40_000
    private const val TIME_PATTERN = "MM-dd HH:mm:ss.SSS"
    private const val DATE_PATTERN = "yyyy-MM-dd HH:mm:ss"

    private val ring = ArrayDeque<String>()
    private var ringChars = 0
    private var loaded = false

    private var app: Context? = null
    private var processLogged = false

    private var lastA11yListed: Boolean? = null
    private var lastA11yGlobal: Boolean? = null
    private var lastA11yCount: Int = -1

    private var lastUnbindAt = 0L
    private var lastUnbindWhere = ""

    /** 当前进程的启动墙钟时间（SystemClock.elapsedRealtime 含休眠，够用） */
    private val processStartWall = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    private fun fmt(t: Long = System.currentTimeMillis()): String =
        SimpleDateFormat(TIME_PATTERN, Locale.US).format(Date(t))

    fun init(ctx: Context) {
        val a = ctx.applicationContext
        var logStart = false
        synchronized(this) {
            if (app == null) app = a
            if (!processLogged) {
                processLogged = true
                logStart = true
            }
        }
        if (logStart) {
            try {
                val sinceSec = (System.currentTimeMillis() - processStartWall) / 1000
                info(
                    "proc",
                    "进程启动 pid=${android.os.Process.myPid()} 启动时刻=${fmt(processStartWall)} " +
                        "（距启动记录 ${sinceSec}s）"
                )
            } catch (_: Throwable) {
            }
        }
    }

    @Synchronized
    fun info(tag: String, msg: String) {
        append(tag, msg, null)
    }

    @Synchronized
    fun error(tag: String, msg: String, t: Throwable) {
        append(tag, msg, t)
    }

    private fun append(tag: String, msg: String, t: Throwable?) {
        try {
            val a = app ?: return
            ensureLoaded(a)
            val clean = msg.replace('\n', ' ').replace('\r', ' ')
            val sb = StringBuilder(clean.length + 200)
            sb.append(fmt()).append(" [").append(tag).append("] ")
                .append(clean).append('\n')
            if (t != null) {
                sb.append(Log.getStackTraceString(t)).append('\n')
            }
            val entry = sb.toString()
            push(entry)
            writeFile(a, entry)
        } catch (_: Throwable) {
            // 记录失败本身绝不能再抛出去
        }
    }

    /** 压入环形缓冲并按条数 / 字符数裁剪（旧的最先丢） */
    private fun push(entry: String) {
        ring.addLast(entry)
        ringChars += entry.length
        while (ring.isNotEmpty() && (ring.size > RING_MAX_ENTRIES || ringChars > RING_MAX_CHARS)) {
            val removed = ring.removeFirst()
            ringChars -= removed.length
        }
        if (ringChars < 0) ringChars = 0
    }

    private fun writeFile(a: Context, entry: String) {
        try {
            val f = File(a.filesDir, FILE_NAME)
            FileOutputStream(f, true).use { out ->
                out.write(entry.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            if (f.length() > FILE_MAX_BYTES) {
                val text = f.readText()
                val kept = tailFrom(text, text.length - FILE_KEEP_BYTES)
                f.writeText(kept)
            }
        } catch (_: Throwable) {
        }
    }

    /** 从 start 处向后找到下一行行首，保证不截断半行 */
    private fun tailFrom(text: String, start: Int): String {
        if (start <= 0) return text
        if (start >= text.length) return ""
        val nl = text.indexOf('\n', start)
        return if (nl >= 0) text.substring(nl + 1) else text.substring(start)
    }

    /** 首次访问时把磁盘上的旧日志读回环形缓冲（进程重启后历史仍在） */
    private fun ensureLoaded(a: Context) {
        if (loaded) return
        loaded = true
        try {
            val f = File(a.filesDir, FILE_NAME)
            if (!f.exists()) return
            val text = f.readText()
            if (text.isEmpty()) return
            val body = tailFrom(text, text.length - RING_MAX_CHARS)
            for (line in body.split('\n')) {
                if (line.isNotEmpty()) push(line + "\n")
            }
        } catch (_: Throwable) {
        }
    }

    fun sizeBytes(ctx: Context): Long = try {
        File(ctx.filesDir, FILE_NAME).let { if (it.exists()) it.length() else 0L }
    } catch (_: Throwable) {
        0L
    }

    fun has(ctx: Context): Boolean = try {
        sizeBytes(ctx) > 0L || synchronized(this) { ring.isNotEmpty() }
    } catch (_: Throwable) {
        false
    }

    @Synchronized
    fun clear(ctx: Context) {
        ring.clear()
        ringChars = 0
        try {
            File(ctx.filesDir, FILE_NAME).delete()
        } catch (_: Throwable) {
        }
        try {
            File(ctx.filesDir, UNBIND_FILE).delete()
        } catch (_: Throwable) {
        }
        lastUnbindAt = 0L
        lastUnbindWhere = ""
    }

    /** 环形缓冲里最近的文本（旧 → 新） */
    @Synchronized
    fun recentText(): String {
        if (ring.isEmpty()) return ""
        val sb = StringBuilder(ringChars)
        for (e in ring) sb.append(e)
        return sb.toString()
    }

    /** 最近 maxLines 行的文本（旧 → 新） */
    private fun recentLines(maxLines: Int): String {
        if (ring.isEmpty()) return ""
        val parts = ArrayList<String>()
        var lines = 0
        val it = ring.descendingIterator()
        while (it.hasNext() && lines < maxLines) {
            val e = it.next()
            parts.add(e)
            var n = 1
            for (c in e) if (c == '\n') n++
            lines += n
        }
        val sb = StringBuilder()
        for (i in parts.indices.reversed()) sb.append(parts[i])
        return sb.toString()
    }

    // ---------------- 只读的系统无障碍状态 ----------------

    /** 只读：本服务是否出现在系统「已启用的无障碍服务」列表里 */
    fun enabledA11yListed(ctx: Context): Boolean = try {
        val expected = ComponentName(ctx, SkipAdAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
        !enabled.isNullOrEmpty() && enabled.split(':').any {
            it.isNotBlank() && ComponentName.unflattenFromString(it) == expected
        }
    } catch (_: Throwable) {
        false
    }

    /** 只读：系统无障碍总开关 */
    fun a11yGlobalEnabled(ctx: Context): Boolean = try {
        Settings.Secure.getInt(
            ctx.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED, 0
        ) == 1
    } catch (_: Throwable) {
        false
    }

    /** 只读：系统已启用无障碍服务的数量（不记录具体包名） */
    fun enabledA11yCount(ctx: Context): Int = try {
        val s = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        s.split(':').count { it.isNotBlank() }
    } catch (_: Throwable) {
        0
    }

    /**
     * 一次性状态快照（只读）：把「这一刻系统/进程处于什么状态」记全，
     * 方便解绑后对照前后两次快照判断是谁关了服务。
     */
    fun snapshot(ctx: Context, where: String): String {
        val listed = enabledA11yListed(ctx)
        val global = a11yGlobalEnabled(ctx)
        val count = enabledA11yCount(ctx)
        val screenOn = try {
            (ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: false
        } catch (_: Throwable) {
            false
        }
        val upSec = (System.currentTimeMillis() - processStartWall) / 1000
        val shizuku = try {
            ShizukuWriteBack.statusShort(ctx)
        } catch (_: Throwable) {
            "未知"
        }
        return "快照[$where] pid=${android.os.Process.myPid()} 进程已运行=${upSec}s " +
            "无障碍服务running=${SkipAdAccessibilityService.running} " +
            "系统总开关=$global 本服务已列出=$listed 已启用服务数=$count 屏幕亮=$screenOn " +
            "VPN拦截=${if (AdBlockVpnService.running) "运行中" else "未运行"} Shizuku=$shizuku"
    }

    fun logSnapshot(ctx: Context, where: String) {
        try {
            info("snap", snapshot(ctx, where))
        } catch (_: Throwable) {
        }
    }

    /**
     * 只读检查系统无障碍状态：任一项变化时才写日志并拍一张快照（不刷屏）。
     * 返回本次是否检测到变化，仅供诊断/展示使用。
     * 注意：这里的 lastA11y* 只是诊断快照状态，**不参与**自动恢复判断
 * （自动恢复由 A11yStateMonitor 自己的 A11yRecoveryPolicy 维护独立状态）。
     */
    @Synchronized
    fun noteA11yState(ctx: Context, where: String): Boolean {
        return try {
            val listed = enabledA11yListed(ctx)
            val global = a11yGlobalEnabled(ctx)
            val count = enabledA11yCount(ctx)
            val prevListed = lastA11yListed
            val prevGlobal = lastA11yGlobal
            val prevCount = lastA11yCount
            val changed = prevListed != listed || prevGlobal != global ||
                (prevCount != -1 && prevCount != count)
            lastA11yListed = listed
            lastA11yGlobal = global
            lastA11yCount = count
            if (!changed) return false
            val what = StringBuilder()
            if (prevListed != listed) what.append("本服务已列出 $prevListed→$listed；")
            if (prevGlobal != global) what.append("系统总开关 $prevGlobal→$global；")
            if (prevCount != -1 && prevCount != count) what.append("已启用服务数 $prevCount→$count；")
            info("a11y", "系统无障碍状态变化（只读，$where）：$what")
            logSnapshot(ctx, "状态变化($where)")
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 解绑时保留「解绑前后」的最近日志：把最近 UNBIND_SNAPSHOT_LINES 行
     * 单独存到 diag-unbind.log（下次解绑时才覆盖），并立即记一条事件。
     */
    @Synchronized
    fun saveUnbindSnapshot(ctx: Context, where: String) {
        try {
            ensureLoaded(ctx)
            lastUnbindAt = System.currentTimeMillis()
            lastUnbindWhere = where
            val recent = recentLines(UNBIND_SNAPSHOT_LINES)
            val head = "===== 解绑/销毁时刻 ${fmt(lastUnbindAt)}（$where）=====\n"
            try {
                File(ctx.filesDir, UNBIND_FILE).writeText(head + recent)
            } catch (_: Throwable) {
            }
            info("a11y", "已保留解绑前后日志（$where，最近 ${recent.length} 字符）")
        } catch (_: Throwable) {
        }
    }

    // ---------------- 导出 ----------------

    private fun appVersion(ctx: Context): String = try {
        val pm = ctx.packageManager
        val pi = pm.getPackageInfo(ctx.packageName, 0)
        "v${pi.versionName} (versionCode ${pi.versionCode})"
    } catch (_: Throwable) {
        "未知"
    }

    private fun systemTags(): String = try {
        Build.VERSION.SECURITY_PATCH
    } catch (_: Throwable) {
        ""
    }

    /**
     * 生成完整可读报告：环境头 + 解绑快照 + 事件日志（环形缓冲） + 上次崩溃记录。
     * 给用户导出前自查隐私用（只含时间、事件类型、机型与版本，不含任何界面文字）。
     */
    @Synchronized
    fun buildReport(ctx: Context): String {
        ensureLoaded(ctx)
        val sb = StringBuilder(8192)
        val now = SimpleDateFormat(DATE_PATTERN, Locale.US).format(Date())
        sb.append("================ disAD 诊断日志 v2 ================\n")
        sb.append("导出时间：").append(now).append('\n')
        sb.append("应用版本：").append(appVersion(ctx)).append('\n')
        sb.append("包名：").append(ctx.packageName).append('\n')
        sb.append("Android：").append(Build.VERSION.RELEASE).append(" (SDK ")
            .append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("机型：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append("（").append(Build.DEVICE).append("）\n")
        sb.append("安全补丁：").append(systemTags()).append('\n')
        sb.append("内核：").append(System.getProperty("os.version") ?: "未知").append('\n')
        sb.append("进程启动：").append(fmt(processStartWall))
            .append("（已运行 ").append((System.currentTimeMillis() - processStartWall) / 1000)
            .append(" 秒）\n")
        sb.append("VPN 拦截：").append(if (AdBlockVpnService.running) "运行中" else "未运行").append('\n')
        sb.append("无障碍服务（当前进程）：")
            .append(if (SkipAdAccessibilityService.running) "已连接 running=true" else "未连接 running=false")
            .append('\n')
        sb.append("无障碍（只读）：系统总开关=").append(a11yGlobalEnabled(ctx))
            .append("，本服务在系统已启用列表=").append(enabledA11yListed(ctx))
            .append("，已启用服务数=").append(enabledA11yCount(ctx)).append('\n')
        sb.append("自动跳过开关 autoSkip=").append(Prefs.autoSkip(ctx))
            .append("，仅无障碍模式 a11yOnly=").append(Prefs.a11yOnly(ctx))
            .append("，OCR 兜底开关=").append(Prefs.ocrFallback(ctx)).append('\n')
        sb.append("Shizuku 自动写回=").append(Prefs.shizukuWriteBack(ctx))
            .append("，Shizuku 状态=").append(
                try {
                    ShizukuWriteBack.statusText(ctx)
                } catch (_: Throwable) {
                    "未知"
                }
            ).append('\n')
        if (lastUnbindAt > 0L) {
            sb.append("最近一次解绑/销毁：").append(fmt(lastUnbindAt))
                .append("（").append(lastUnbindWhere).append("）\n")
        }
        sb.append("\n—— 记录范围 ——\n")
        sb.append("· 时间、事件类型（只记类型，不记窗口文字、屏幕内容、应用内数据）\n")
        sb.append("· 无障碍服务连接 / 解绑 / 重绑 / 销毁 / 中断、进程启动（每次附系统状态快照）\n")
        sb.append("· 系统无障碍状态变化（总开关 / 已启用列表 / 数量，只读）\n")
        sb.append("· 扫描流程异常与未捕获异常（含堆栈）\n")
        sb.append("· Shizuku 读写回结果（仅状态与成功/失败，不记录其它内容）\n")
        sb.append("· 版本、Android 版本、机型、VPN 是否运行、屏幕是否点亮\n\n")

        sb.append("================ 解绑前后日志快照 ================\n")
        try {
            val uf = File(ctx.filesDir, UNBIND_FILE)
            if (uf.exists()) {
                val u = uf.readText()
                if (u.length > UNBIND_REPORT_CHARS) {
                    sb.append("…（较早的 ${u.length - UNBIND_REPORT_CHARS} 个字符已省略）\n")
                    sb.append(u.substring(u.length - UNBIND_REPORT_CHARS))
                } else {
                    sb.append(u)
                }
                if (!u.endsWith("\n")) sb.append('\n')
            } else {
                sb.append("（尚无可用的解绑快照：本次安装后还没发生过解绑/销毁）\n")
            }
        } catch (_: Throwable) {
            sb.append("（读取解绑快照失败）\n")
        }

        sb.append("\n================ 事件日志（环形缓冲 ${ring.size} 条 / ${ringChars} 字符）================\n")
        var logText = recentText()
        if (logText.isEmpty()) {
            logText = try {
                val f = File(ctx.filesDir, FILE_NAME)
                if (f.exists()) f.readText() else "（暂无日志）\n"
            } catch (t: Throwable) {
                "（读取日志失败：${t.message}）\n"
            }
        }
        val trimmed = if (logText.length > MAX_REPORT_EVENTS_CHARS) {
            "…（较早的 ${logText.length - MAX_REPORT_EVENTS_CHARS} 个字符已省略，只保留最近一段）\n" +
                logText.substring(logText.length - MAX_REPORT_EVENTS_CHARS)
        } else {
            logText
        }
        sb.append(trimmed)
        if (!trimmed.endsWith("\n")) sb.append('\n')

        val crash = CrashLog.read(ctx)
        if (crash != null) {
            sb.append("\n================ 上次崩溃记录 ================\n")
            sb.append(crash)
            if (!crash.endsWith("\n")) sb.append('\n')
        }
        return sb.toString()
    }
}
