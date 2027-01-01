package com.kalvsupu.disad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WriteBackGuardTest {

    @Test
    fun onlyOneInFlightAtATime() {
        val g = WriteBackGuard()
        assertTrue(g.tryStart(1_000, true) is WriteBackGuard.Gate.Allow)
        val second = g.tryStart(1_001, true)
        assertTrue(second is WriteBackGuard.Gate.Deny)
        assertTrue((second as WriteBackGuard.Gate.Deny).message.contains("已有写回任务"))
        assertTrue(g.tryStart(1_001, false) is WriteBackGuard.Gate.Deny)
        g.finish(1_002, true, true)
    }

    @Test
    fun successHoldBlocksImmediateRepeat() {
        val g = WriteBackGuard(successHoldMs = 15_000)
        assertTrue(g.tryStart(0, true) is WriteBackGuard.Gate.Allow)
        g.finish(1_000, true, true)
        assertTrue(g.tryStart(1_000 + 5_000, true) is WriteBackGuard.Gate.Deny)
        assertTrue(g.tryStart(1_000 + 15_000, true) is WriteBackGuard.Gate.Allow)
        g.finish(1_000 + 15_000, true, true)
    }

    @Test
    fun manualWriteIgnoresAutoCooldowns() {
        val g = WriteBackGuard()
        assertTrue(g.tryStart(0, true) is WriteBackGuard.Gate.Allow)
        g.finish(0, true, false) // 失败 → 自动写回退避
        assertTrue(g.tryStart(1_000, true) is WriteBackGuard.Gate.Deny)
        // 用户手动点击仍然可以立即执行
        assertTrue(g.tryStart(1_000, false) is WriteBackGuard.Gate.Allow)
        g.finish(1_001, false, true)
    }

    @Test
    fun failureBackoffDoublesAndResetsOnSuccess() {
        val g = WriteBackGuard(baseBackoffMs = 30_000, maxBackoffMs = 600_000, successHoldMs = 15_000)
        var t = 0L
        // 第 1 次失败 → 退避 30 秒
        assertTrue(g.tryStart(t, true) is WriteBackGuard.Gate.Allow)
        g.finish(t, true, false)
        assertTrue(g.tryStart(t + 29_999, true) is WriteBackGuard.Gate.Deny)
        // 第 2 次失败 → 退避 60 秒
        t += 30_000
        assertTrue(g.tryStart(t, true) is WriteBackGuard.Gate.Allow)
        g.finish(t, true, false)
        assertTrue(g.tryStart(t + 59_999, true) is WriteBackGuard.Gate.Deny)
        // 第 3 次失败 → 退避 120 秒
        t += 60_000
        assertTrue(g.tryStart(t, true) is WriteBackGuard.Gate.Allow)
        g.finish(t, true, false)
        assertTrue(g.tryStart(t + 119_999, true) is WriteBackGuard.Gate.Deny)
        // 成功 → 失败计数清零、退避清除，只保留成功后的短冷却
        t += 120_000
        assertTrue(g.tryStart(t, true) is WriteBackGuard.Gate.Allow)
        g.finish(t, true, true)
        assertEquals(0, g.failStreakForTest())
        assertTrue(g.tryStart(t + 5_000, true) is WriteBackGuard.Gate.Deny)
        assertTrue(g.tryStart(t + 15_000, true) is WriteBackGuard.Gate.Allow)
        g.finish(t + 15_000, true, true)
    }

    @Test
    fun tooManyAttemptsInWindowTriggersCooldown() {
        val g = WriteBackGuard(
            windowMs = 60_000,
            maxPerWindow = 5,
            baseBackoffMs = 30_000,
            successHoldMs = 0
        )
        for (i in 0 until 5) {
            val t = i * 100L
            assertTrue(g.tryStart(t, true) is WriteBackGuard.Gate.Allow)
            g.finish(t, true, true)
        }
        val denied = g.tryStart(1_000L, true)
        assertTrue(denied is WriteBackGuard.Gate.Deny)
        assertTrue((denied as WriteBackGuard.Gate.Deny).message.contains("过于频繁"))
        // 冷却到期但 60 秒窗口内仍有 5 次 → 继续拒绝
        assertTrue(g.tryStart(1_000L + 30_000, true) is WriteBackGuard.Gate.Deny)
        // 越过 60 秒窗口后可再次尝试
        assertTrue(g.tryStart(61_000L, true) is WriteBackGuard.Gate.Allow)
        g.finish(61_000L, true, true)
    }
}
