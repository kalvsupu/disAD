package com.kalvsupu.disad

import android.app.Application

class DisAdApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 诊断日志：进程启动时间（排查无障碍被系统关掉时需要）
        try {
            Diagnostics.init(this)
        } catch (_: Throwable) {
        }
        // 把上次的累计计数和近 N 次 DNS 记录读回来（重启后不该归零/变空）
        try {
            BlockStats.load(this)
            DnsLog.loadFromDisk(this)
        } catch (_: Throwable) {
        }
        // Shizuku 监听（仅记录连接/授权状态）与无障碍状态监听（只读；用于排查与可选写回）
        try {
            ShizukuWriteBack.init()
        } catch (_: Throwable) {
        }
        try {
            A11yStateMonitor.start(this)
        } catch (_: Throwable) {
        }
        // 每周核对一次 GitHub 最新版本（够一周才真的联网，失败静默）
        try {
            UpdateCheck.maybeCheckAsync(this)
        } catch (_: Throwable) {
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                CrashLog.record(this, "未捕获异常（线程 ${thread.name}）", error)
            } catch (_: Throwable) {
            }
            try {
                Diagnostics.error("crash", "未捕获异常（线程 ${thread.name}）", error)
            } catch (_: Throwable) {
            }
            // 交给上一个处理器（系统默认），保持正常崩溃行为
            previous?.uncaughtException(thread, error)
        }
    }
}
