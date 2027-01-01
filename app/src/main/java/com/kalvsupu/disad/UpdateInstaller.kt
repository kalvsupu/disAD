package com.kalvsupu.disad

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内更新：把 GitHub Release 的 APK 下载到应用缓存目录，再通过 PackageInstaller 会话安装。
 *
 * 不需要存储权限，也不需要 FileProvider；系统会弹出标准的安装确认界面。
 * 安装前需要用户授予「安装未知应用」权限（Android 8+），由界面调用 canInstall() 检查。
 */
object UpdateInstaller {
    private const val TAG = "disAD"
    const val ACTION_INSTALL_STATUS = "com.kalvsupu.disad.action.UPDATE_INSTALL_STATUS"

    data class Result(val ok: Boolean, val message: String)

    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "disad-update-dl").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)

    fun canInstall(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    } catch (_: Throwable) {
        false
    }

    fun isDownloading(): Boolean = busy.get()

    private fun deliver(onResult: (Result) -> Unit, result: Result) {
        main.post { onResult(result) }
    }

    /**
     * 后台下载 APK 并调起安装。
     * onProgress 回调 0..100（主线程）；onDone 在下载并提交安装会话后回调（主线程）。
     */
    fun downloadAndInstall(
        ctx: Context,
        info: UpdateCheck.ReleaseInfo,
        onProgress: (Int) -> Unit,
        onDone: (Result) -> Unit
    ) {
        val app = ctx.applicationContext
        val url = info.apkUrl
        if (url.isNullOrBlank()) {
            deliver(onDone, Result(false, "这个版本没有可下载的 APK，已改为打开下载页"))
            return
        }
        if (!busy.compareAndSet(false, true)) {
            deliver(onDone, Result(false, "已有更新正在下载"))
            return
        }
        try {
            pool.execute {
                val tmp = File(app.cacheDir, "update.apk")
                var result: Result
                try {
                    val length = download(app, url, tmp) { pct ->
                        main.post { onProgress(pct) }
                    }
                    // 下载完成后再创建安装会话（系统可能在 MIUI 等 ROM 上做校验）
                    val installer = app.packageManager.packageInstaller
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                        setSize(length)
                    }
                    val sessionId = installer.createSession(params)
                    var session: PackageInstaller.Session? = null
                    var committed = false
                    try {
                        session = installer.openSession(sessionId)
                        session.openWrite("base.apk", 0, length).use { out ->
                            tmp.inputStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                }
                            }
                            session.fsync(out)
                        }
                        val statusIntent = Intent(app, UpdateInstallReceiver::class.java)
                            .setAction(ACTION_INSTALL_STATUS)
                            .putExtra(EXTRA_SESSION_ID, sessionId)
                        val pi = PendingIntent.getBroadcast(
                            app,
                            sessionId,
                            statusIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                        )
                        session.commit(pi.intentSender)
                        committed = true
                        result = Result(true, "下载完成，正在调起安装…")
                    } catch (t: Throwable) {
                        if (!committed) {
                            try {
                                installer.abandonSession(sessionId)
                            } catch (_: Throwable) {
                            }
                        }
                        throw t
                    } finally {
                        try {
                            session?.close()
                        } catch (_: Throwable) {
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "应用内更新失败：${t.message}")
                    try {
                        Diagnostics.error("update", "应用内更新失败", t)
                    } catch (_: Throwable) {
                    }
                    result = Result(false, "下载/安装失败：${t.message ?: t.javaClass.simpleName}")
                } finally {
                    busy.set(false)
                }
                deliver(onDone, result)
            }
        } catch (t: Throwable) {
            busy.set(false)
            val msg = "无法开始下载：${t.message ?: t.javaClass.simpleName}"
            Log.w(TAG, msg)
            deliver(onDone, Result(false, msg))
        }
    }

    /** 下载到文件，返回字节数；onProgress 在主线程回调 0..100 */
    private fun download(app: Context, url: String, dest: File, onProgress: (Int) -> Unit): Long {
        if (dest.exists()) dest.delete()
        dest.parentFile?.mkdirs()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "disAD-android-updater")
            setRequestProperty("Accept", "application/octet-stream")
            useCaches = false
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }
            if (done <= 0L) throw IllegalStateException("下载内容为空")
            if (total > 0 && done != total) throw IllegalStateException("下载不完整（$done/$total）")
            onProgress(100)
            return done
        } finally {
            conn.disconnect()
        }
    }

    internal const val EXTRA_SESSION_ID = "sessionId"

    internal fun onInstallStatus(ctx: Context, intent: Intent) {
        val sessionId = intent.getIntExtra(EXTRA_SESSION_ID, -1)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        try {
            Diagnostics.info("update", "安装会话 $sessionId 状态=$status ${msg.take(200)}")
        } catch (_: Throwable) {
        }
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // 系统要求用户确认：把系统给的确认 Intent 拉起来
                val confirm = getConfirmIntent(intent)
                if (confirm == null) {
                    toast(ctx, "无法调起安装确认界面")
                    return
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(confirm)
                } catch (t: Throwable) {
                    Log.w(TAG, "调起安装确认失败：${t.message}")
                    toast(ctx, "调起安装界面失败：${t.message}")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                cleanup(ctx)
                toast(ctx, "disAD 更新完成")
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                cleanup(ctx)
                toast(ctx, "已取消安装")
            }
            else -> {
                Log.w(TAG, "安装失败：status=$status $msg")
                try {
                    Diagnostics.error("update", "安装失败：status=$status $msg", IllegalStateException("install failed"))
                } catch (_: Throwable) {
                }
                toast(ctx, "安装失败：${msg.take(80).ifBlank { "状态码 $status" }}")
            }
        }
    }

    private fun getConfirmIntent(intent: Intent): Intent? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
        } catch (_: Throwable) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
    }

    private fun cleanup(ctx: Context) {
        try {
            File(ctx.cacheDir, "update.apk").delete()
        } catch (_: Throwable) {
        }
    }

    private fun toast(ctx: Context, text: String) {
        main.post {
            try {
                Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }
}

/** 接收 PackageInstaller 会话状态广播（清单中注册，exported=false）。 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == UpdateInstaller.ACTION_INSTALL_STATUS) {
            UpdateInstaller.onInstallStatus(context.applicationContext, intent)
        }
    }
}
