package com.kalvsupu.disad

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 每次打开 App 去 GitHub 查一次最新 Release。
 *
 * 只发一个 GET /repos/.../releases/latest，不携带任何用户数据（GitHub 侧只能看到 IP 和 UA），
 * 拿到 tag_name 后与本地 versionName 比大小；有新版时由界面弹窗提示（可应用内下载或跳过此版本）。
 *
 * 并发/周期/版本比较的核心逻辑在 [UpdateCheckCore] / [UpdatePolicy] / [VersionCompare]（纯逻辑可单测），
 * 这里只负责 Android 侧的线程、Prefs、网络与通知。
 * 所有 onDone 回调都统一 post 到主线程（成功、失败、忙碌、未到时间、开关关闭都一样）。
 */
object UpdateCheck {
    private const val TAG = "disAD"
    private const val API = "https://api.github.com/repos/kalvsupu/disAD/releases/latest"
    private const val DOWNLOAD_PAGE = "https://github.com/kalvsupu/disAD/releases/latest"
    private const val CHANNEL = "disad_update"
    private const val NOTIF_ID = 1005

    const val BUSY_MESSAGE = "上一次检查还没结束"
    private const val RELEASES_PAGE = "https://github.com/kalvsupu/disAD/releases/latest"

    /** 最新 Release 的信息（tag、更新说明、APK 资产地址、大小） */
    data class ReleaseInfo(
        val tag: String,
        val notes: String,
        val apkUrl: String?,
        val htmlUrl: String?,
        val size: Long
    )

    @Volatile
    var latestRelease: ReleaseInfo? = null
        private set

    /** 界面是否在前台（由 MainActivity onResume/onPause 设置） */
    @Volatile
    var foreground = false

    fun latestPageUrl(): String = latestRelease?.htmlUrl?.takeIf { it.isNotBlank() } ?: RELEASES_PAGE

    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bk-update").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var core: UpdateCheckCore? = null

    private fun coreFor(app: Context): UpdateCheckCore {
        core?.let { return it }
        synchronized(this) {
            core?.let { return it }
            val c = UpdateCheckCore(
                fetchTag = { fetchLatestTag() },
                localVersion = { localVersion(app) },
                now = { System.currentTimeMillis() },
                saveLastCheckAt = { Prefs.setUpdateLastCheckAt(app, it) },
                saveLastOk = { Prefs.setUpdateLastOk(app, it) },
                saveLatestTag = { Prefs.setUpdateLatest(app, it) },
                notifyNewVersion = { tag, local -> notifyNewVersion(app, tag, local) },
                isSkipped = { tag -> Prefs.updateSkippedTag(app) == tag },
                onLog = { Log.i(TAG, "检查更新：$it") },
                onError = { msg, t ->
                    Log.w(TAG, "$msg：${t.message ?: t.javaClass.simpleName}")
                    try {
                        Diagnostics.error("update", msg, t)
                    } catch (_: Throwable) {
                    }
                }
            )
            core = c
            return c
        }
    }

    /** 所有回调统一在主线程执行 */
    private fun deliver(onDone: ((String) -> Unit)?, message: String) {
        if (onDone == null) return
        main.post { onDone.invoke(message) }
    }

    /** 每次打开 App 调用：只要开着更新检查就立刻发请求（不再按周/小时节流） */
    fun maybeCheckAsync(ctx: Context, onDone: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        if (!Prefs.updateCheck(app)) {
            deliver(onDone, "更新检查已关闭")
            return
        }
        checkAsync(app, manual = false, onDone = onDone)
    }

    /** 手动检查：无视周期，但同一时刻只跑一个（并发锁在 UpdateCheckCore 里用 AtomicBoolean CAS 实现） */
    fun checkAsync(ctx: Context, manual: Boolean, onDone: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        val c = coreFor(app)
        if (!c.tryAcquire()) {
            deliver(onDone, BUSY_MESSAGE)
            return
        }
        try {
            pool.execute {
                var message = ""
                try {
                    message = c.execute(manual)
                } catch (t: Throwable) {
                    message = "检查失败：${t.message ?: t.javaClass.simpleName}"
                    Log.w(TAG, "检查更新失败：${t.message}")
                    try {
                        Diagnostics.error("update", "检查更新异常", t)
                    } catch (_: Throwable) {
                    }
                } finally {
                    c.release()
                }
                deliver(onDone, message)
            }
        } catch (t: Throwable) {
            c.release()
            val msg = "检查失败：${t.message ?: t.javaClass.simpleName}"
            Log.w(TAG, "检查更任务提交失败：${t.message}")
            try {
                Diagnostics.error("update", "检查更新任务提交失败", t)
            } catch (_: Throwable) {
            }
            deliver(onDone, msg)
        }
    }

    private fun fetchLatestTag(): String {
        val conn = (URL(API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "disAD-android-update-check")
            useCaches = false
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val body = BufferedReader(conn.inputStream.bufferedReader()).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            if (tag.isNotEmpty()) {
                val assets = json.optJSONArray("assets")
                var apkUrl: String? = null
                var apkSize = -1L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url").takeIf { it.isNotBlank() }
                            apkSize = a.optLong("size", -1L)
                            if (name.startsWith("disAD", ignoreCase = true)) break
                        }
                    }
                }
                latestRelease = ReleaseInfo(
                    tag = tag,
                    notes = json.optString("body", "").trim(),
                    apkUrl = apkUrl,
                    htmlUrl = json.optString("html_url", "").takeIf { it.isNotBlank() },
                    size = apkSize
                )
                return tag
            }
            return json.optString("name").trim()
        } finally {
            conn.disconnect()
        }
    }

    /** 本地版本号读取失败返回 null（不允许用 "0" 参与比较） */
    private fun localVersion(ctx: Context): String? = try {
        val v = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        if (v.isNullOrBlank()) null else v
    } catch (t: Throwable) {
        Log.w(TAG, "读取本地版本号失败：${t.message}")
        null
    }

    /**
     * 远端版本是否比本地新。
     * 规则见 [VersionCompare]：数字段逐段按数值比，正式版 > rc > beta，支持 v 前缀 / beta1 写法；
     * 任一版本号无法解析一律返回 false（不提示更新）。
     */
    fun isNewer(remote: String, local: String): Boolean = VersionCompare.isNewer(remote, local)

    private fun notifyNewVersion(ctx: Context, tag: String, local: String) {
        try {
            // 界面在前台时会弹窗提示，不再重复发系统通知
            if (foreground) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm == null) {
                Log.w(TAG, "更新通知失败：NotificationManager 为空")
                Diagnostics.error("update", "更新通知失败：NotificationManager 为空", IllegalStateException("no NotificationManager"))
                return
            }
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL,
                        "版本更新提醒",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        setShowBadge(false)
                        description = "每次打开 App 核对 GitHub 最新版本，有新版时提醒"
                    }
                )
            }
            val open = PendingIntent.getActivity(
                ctx,
                0,
                Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD_PAGE)),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.app.Notification.Builder(ctx, CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(ctx)
            }
            val n = builder
                .setContentTitle("disAD 有新版本")
                .setContentText("$tag 已发布（当前 v$local）· 点此打开下载页")
                .setSmallIcon(R.drawable.ic_notify)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (t: Throwable) {
            Log.w(TAG, "更新通知发送失败：${t.message}")
            try {
                Diagnostics.error("update", "更新通知发送失败", t)
            } catch (_: Throwable) {
            }
        }
    }
}
