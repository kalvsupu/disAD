package com.kalvsupu.disad

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 版本更新检查的核心逻辑（纯逻辑，不依赖 Android，便于单元测试）。
 *
 * 说明：
 *  · busy 用 AtomicBoolean.compareAndSet 做并发锁：同一时刻只允许一次检查，
 *    并发调用直接返回「上一次检查还没结束」，不会排队重复发请求；
 *  · 无论成功、失败、还是版本号读不出来，都会调用 saveLastCheckAt 记录本次检查时间，
 *    失败时把 saveLastOk 置 false（仅用于界面提示上次检查失败）；
 *  · 本地版本号读取失败时 localVersion() 返回 null —— 不参与比较、不通知
 *    （绝不能拿 "0" 当本地版本）；
 *  · 远端/本地任一版本号无法解析时只提示跳过比较，不通知更新。
 */
internal class UpdateCheckCore(
    private val fetchTag: () -> String?,
    private val localVersion: () -> String?,
    private val now: () -> Long,
    private val saveLastCheckAt: (Long) -> Unit,
    private val saveLastOk: (Boolean) -> Unit,
    private val saveLatestTag: (String) -> Unit,
    private val notifyNewVersion: (String, String) -> Unit,
    private val isSkipped: (String) -> Boolean = { false },
    private val onLog: (String) -> Unit = {},
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {
    data class Outcome(val ran: Boolean, val message: String)

    private val busy = AtomicBoolean(false)

    /** 尝试拿锁；拿不到返回 false（说明已有检查在跑） */
    fun tryAcquire(): Boolean = busy.compareAndSet(false, true)

    /** 释放锁（必须与成功的 tryAcquire 配对） */
    fun release() {
        busy.set(false)
    }

    /** 拿锁并同步执行一次完整检查；并发调用直接返回 busy 结果 */
    fun tryCheck(manual: Boolean): Outcome {
        if (!tryAcquire()) return Outcome(false, "上一次检查还没结束")
        return try {
            Outcome(true, execute(manual))
        } finally {
            release()
        }
    }

    /** 执行一次检查（调用方必须已持有锁）；任何异常都在内部消化并返回可读消息 */
    fun execute(manual: Boolean): String {
        var message: String
        try {
            val tag = fetchTag()?.trim().orEmpty()
            val time = now()
            if (tag.isEmpty()) {
                saveLastCheckAt(time)
                saveLastOk(false)
                message = "没读到版本号"
            } else {
                val local = localVersion()
                if (local.isNullOrBlank()) {
                    // 本地版本号读不出来：只记下远端版本，不比较、不通知
                    saveLatestTag(tag)
                    saveLastCheckAt(time)
                    saveLastOk(true)
                    message = "已获取最新版本 $tag，但本机版本号读取失败，跳过比较"
                } else {
                    val cmp = VersionCompare.compare(tag, local)
                    if (cmp == null) {
                        saveLastCheckAt(time)
                        saveLastOk(false)
                        message = "版本号格式无法识别（远端 $tag，本地 $local），跳过比较"
                    } else {
                        saveLatestTag(tag)
                        saveLastCheckAt(time)
                        saveLastOk(true)
                        if (cmp > 0) {
                            message = "发现新版本 $tag（当前 v$local）"
                            // 用户选择「跳过此版本」后，不再为这个版本弹通知/提醒
                            if (!manual && !isSkipped(tag)) notifyNewVersion(tag, local)
                        } else {
                            message = "已是最新 v$local"
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            // ★ 请求/解析失败也要记下检查时间：否则每次启动都会立刻重发请求
            try {
                saveLastCheckAt(now())
            } catch (_: Throwable) {
            }
            try {
                saveLastOk(false)
            } catch (_: Throwable) {
            }
            message = "检查失败：${t.message ?: t.javaClass.simpleName}"
            try {
                onError("检查更新失败", t)
            } catch (_: Throwable) {
            }
        }
        try {
            onLog(message)
        } catch (_: Throwable) {
        }
        return message
    }
}
