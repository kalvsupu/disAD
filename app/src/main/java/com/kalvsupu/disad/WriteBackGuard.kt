package com.kalvsupu.disad

/**
 * Shizuku 写回的并发/冷却/退避/频率限制（纯逻辑，不依赖 Android，便于单元测试）。
 *
 *  · inFlight：同一时刻只允许一个写回任务（重复触发直接拒绝）；
 *  · 成功后冷却 successHoldMs：刚写回成功又被系统立刻移除时，先等系统稳定再处理，避免互相拉扯；
 *  · 失败后指数退避：baseBackoffMs → 2× → 4× …，上限 maxBackoffMs；成功后清零；
 *  · auto 模式窗口限速：windowMs 内最多 maxPerWindow 次，超出后额外冷却 baseBackoffMs；
 *  · 手动写回（auto=false）只受 inFlight 限制，不受冷却/退避/频率限制。
 */
internal class WriteBackGuard(
    private val windowMs: Long = 60_000L,
    private val maxPerWindow: Int = 5,
    private val baseBackoffMs: Long = 30_000L,
    private val maxBackoffMs: Long = 600_000L,
    private val successHoldMs: Long = 15_000L,
) {
    sealed class Gate {
        object Allow : Gate()
        data class Deny(val message: String) : Gate()
    }

    private val attempts = ArrayDeque<Long>()
    private var backoffUntil = 0L
    private var holdUntil = 0L
    private var failStreak = 0
    private var inFlight = false

    @Synchronized
    fun tryStart(now: Long, auto: Boolean): Gate {
        if (inFlight) return Gate.Deny("已有写回任务正在执行")
        if (auto) {
            if (now < holdUntil) {
                return Gate.Deny("刚写回成功，冷却中（还剩 ${ceilSec(holdUntil - now)} 秒）")
            }
            if (now < backoffUntil) {
                return Gate.Deny("上次写回失败，退避中（还剩 ${ceilSec(backoffUntil - now)} 秒）")
            }
            while (attempts.isNotEmpty() && now - attempts.first() >= windowMs) {
                attempts.removeFirst()
            }
            if (attempts.size >= maxPerWindow) {
                backoffUntil = now + baseBackoffMs
                return Gate.Deny(
                    "自动写回过于频繁（${windowMs / 1000} 秒内 ${attempts.size} 次），冷却 ${baseBackoffMs / 1000} 秒"
                )
            }
            attempts.addLast(now)
        }
        inFlight = true
        return Gate.Allow
    }

    /** 任务结束：ok 表示「重新读取系统状态确认已恢复」，不是 shell 退出码 */
    @Synchronized
    fun finish(now: Long, auto: Boolean, ok: Boolean) {
        inFlight = false
        if (ok) {
            failStreak = 0
            backoffUntil = 0L
            if (auto) holdUntil = now + successHoldMs
        } else if (auto) {
            failStreak++
            backoffUntil = now + backoffFor(failStreak)
        }
    }

    private fun backoffFor(streak: Int): Long {
        var wait = baseBackoffMs
        var i = 1
        while (i < streak && wait < maxBackoffMs) {
            wait *= 2
            i++
        }
        return minOf(wait, maxBackoffMs)
    }

    private fun ceilSec(ms: Long): Long = (ms + 999) / 1000

    @Synchronized
    fun isInFlight(): Boolean = inFlight

    @Synchronized
    fun failStreakForTest(): Int = failStreak
}

/** Shizuku 写回的前置条件与结果判定（纯逻辑，便于单元测试） */
internal object ShizukuWriteBackRules {
    /** 返回 null 表示可以继续；否则是给用户/日志看的原因 */
    fun prerequisiteError(installed: Boolean, binderAlive: Boolean, authorized: Boolean): String? = when {
        !installed -> "未安装 Shizuku"
        !binderAlive -> "Shizuku 服务未运行（连接已断开）"
        !authorized -> "Shizuku 服务已运行但未授权 disAD"
        else -> null
    }

    /**
     * 写回是否成功必须以「重新读取到的系统状态」为准：
     * 本服务已在已启用列表且无障碍总开关为开才算恢复；shell 退出码不参与判定。
     */
    fun stateRecovered(listedAfter: Boolean, globalAfter: Boolean): Boolean = listedAfter && globalAfter
}
