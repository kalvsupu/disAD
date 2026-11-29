package com.kalvsupu.disad

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 每周去 GitHub 查一次最新 Release。
 *
 * 只发一个 GET /repos/.../releases/latest，不携带任何用户数据（GitHub 侧只能看到 IP 和 UA），
 * 拿到 tag_name 后与本地 versionName 比大小；有新版才发一条通知。
 */
object UpdateCheck {
    private const val TAG = "disAD"
    private const val API = "https://api.github.com/repos/kalvsupu/disAD/releases/latest"
    private const val DOWNLOAD_PAGE = "https://github.com/kalvsupu/disAD/releases/latest"
    private const val CHANNEL = "disad_update"
    private const val NOTIF_ID = 1005
    private const val WEEK_MS = 7L * 24 * 3600 * 1000
    private const val RETRY_MS = 6L * 3600 * 1000

    private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "bk-update") }

    @Volatile
    private var busy = false

    /** 启动时调用：够一周了才真的发请求 */
    fun maybeCheckAsync(ctx: Context, onDone: ((String) -> Unit)? = null) {
        val app = ctx.applicationContext
        if (!Prefs.updateCheck(app)) return
        val now = System.currentTimeMillis()
        val last = Prefs.updateLastCheckAt(app)
        val wait = if (Prefs.updateLatest(app).isBlank()) RETRY_MS else WEEK_MS
        if (last > 0 && now - last < wait) return
        checkAsync(app, manual = false, onDone = onDone)
    }

    /** 手动检查：无视周期，但同一时刻只跑一个 */
    fun checkAsync(ctx: Context, manual: Boolean, onDone: ((String) -> Unit)? = null) {
        if (busy) {
            onDone?.invoke("上一次检查还没结束")
            return
        }
        busy = true
        val app = ctx.applicationContext
        pool.execute {
            var message = ""
            try {
                val tag = fetchLatestTag()
                val local = localVersion(app)
                Prefs.setUpdateLastCheckAt(app, System.currentTimeMillis())
                if (tag.isBlank()) {
                    message = "没读到版本号"
                } else {
                    Prefs.setUpdateLatest(app, tag)
                    if (isNewer(tag, local)) {
                        message = "发现新版本 $tag（当前 v$local）"
                        if (!manual) notifyNewVersion(app, tag, local)
                    } else {
                        message = "已是最新 v$local"
                    }
                }
                Log.i(TAG, "检查更新：远端=$tag 本地=$local → $message")
            } catch (t: Throwable) {
                message = "检查失败：${t.message ?: t.javaClass.simpleName}"
                Log.w(TAG, "检查更新失败：${t.message}")
            } finally {
                busy = false
            }
            if (onDone != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { onDone.invoke(message) }
            }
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
            if (tag.isNotEmpty()) return tag
            return json.optString("name").trim()
        } finally {
            conn.disconnect()
        }
    }

    private fun localVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (_: Throwable) {
        "0"
    }

    /** 只看数字段：v2.6.10 > v2.6.9，v2.6.2-beta 当作 2.6.2 */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
            .split('.', '-', '+', '_').map { it.toIntOrNull() ?: 0 }
        val a = parts(remote)
        val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun notifyNewVersion(ctx: Context, tag: String, local: String) {
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL,
                        "版本更新提醒",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        setShowBadge(false)
                        description = "每周核对一次 GitHub 最新版本，有新版时提醒"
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
        } catch (_: Throwable) {
        }
    }
}
