package com.kalvsupu.disad

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yRecoveryPolicyTest {

    private fun snap(listed: Boolean, global: Boolean, running: Boolean = listed) =
        A11yRecoveryPolicy.Snap(listed, global, running)

    @Test
    fun normalStartArmsButDoesNotTrigger() {
        val p = A11yRecoveryPolicy()
        val d0 = p.step(snap(true, true), "启动", autoEnabled = true, shizukuReady = true)
        assertTrue(d0.baseline)
        assertFalse(d0.trigger)
        assertNotNull(d0.log)
        assertTrue(p.armed)
        val d1 = p.step(snap(true, true), "轮询", true, true)
        assertFalse(d1.baseline)
        assertFalse(d1.trigger)
    }

    @Test
    fun restartWithShizukuEnabledWritesBackOnce() {
        // 新进程：启动时本服务已不在列表，但自动写回开关开、总开关开、Shizuku 就绪 → 自动写回一次
        val p = A11yRecoveryPolicy()
        val d = p.step(snap(false, true, running = false), "启动", true, true)
        assertTrue(d.baseline)
        assertTrue(d.trigger)
        assertNotNull(d.reason)
        assertFalse(p.armed)
        // 连续多次检测到未启用：不重复触发
        val d2 = p.step(snap(false, true, running = false), "轮询", true, true)
        assertFalse(d2.trigger)
        assertFalse(p.armed)
    }

    @Test
    fun restartWaitsForShizukuThenWritesBack() {
        val p = A11yRecoveryPolicy()
        // 启动时 Shizuku 尚未就绪 → 先不写回
        val d0 = p.step(snap(false, true, running = false), "启动", true, false)
        assertTrue(d0.baseline)
        assertFalse(d0.trigger)
        // 仍未就绪 → 继续等待
        assertFalse(p.step(snap(false, true, running = false), "轮询", true, false).trigger)
        // Shizuku 就绪 → 写回一次
        val d1 = p.step(snap(false, true, running = false), "Shizuku 已连接", true, true)
        assertTrue(d1.trigger)
        // 之后不再重复
        assertFalse(p.step(snap(false, true, running = false), "轮询", true, true).trigger)
    }

    @Test
    fun restartRestoresEvenWhenMasterSwitchIsAlsoOff() {
        val p = A11yRecoveryPolicy()
        // 新进程启动时系统把总开关也关了：自动写回已开 + Shizuku 就绪 → 重启后恢复一次
        val d = p.step(snap(false, false, running = false), "启动", true, true)
        assertTrue(d.baseline)
        assertTrue(d.trigger)
        assertNotNull(d.reason)
        assertFalse(p.armed)
        // 连续多次检测到未启用：不重复触发
        assertFalse(p.step(snap(false, false, running = false), "轮询", true, true).trigger)
        assertFalse(p.step(snap(false, false, running = false), "轮询", true, true).trigger)
    }

    @Test
    fun restartWithMasterSwitchOffWaitsForShizukuThenWritesBack() {
        val p = A11yRecoveryPolicy()
        val d0 = p.step(snap(false, false, running = false), "启动", true, false)
        assertTrue(d0.baseline)
        assertFalse(d0.trigger)
        // Shizuku 就绪一点 → 写回一次
        val d1 = p.step(snap(false, false, running = false), "Shizuku 已连接", true, true)
        assertTrue(d1.trigger)
        // 之后不再重复
        assertFalse(p.step(snap(false, false, running = false), "轮询", true, true).trigger)
    }

    @Test
    fun restartWithoutAutoEnabledDoesNotWriteBack() {
        val p = A11yRecoveryPolicy()
        val d = p.step(snap(false, true, running = false), "启动", autoEnabled = false, shizukuReady = true)
        assertTrue(d.baseline)
        assertFalse(d.trigger)
    }

    @Test
    fun systemRemovalWhileRunningTriggersOnce() {
        val p = A11yRecoveryPolicy()
        p.step(snap(true, true), "启动", true, true)
        val d = p.step(snap(false, true, running = false), "设置变更", true, true)
        assertTrue(d.trigger)
        assertNotNull(d.reason)
        // 连续多次检测到服务未启用：不重复触发
        val again = p.step(snap(false, true, running = false), "轮询", true, true)
        assertFalse(again.trigger)
        val again2 = p.step(snap(false, true, running = false), "轮询", true, true)
        assertFalse(again2.trigger)
    }

    @Test
    fun userTurningOffMasterSwitchIsRespected() {
        val p = A11yRecoveryPolicy()
        p.step(snap(true, true), "启动", true, true)
        // 用户主动关闭无障碍总开关：不写回，解除武装
        val off = p.step(snap(false, false, running = false), "设置变更", true, true)
        assertFalse(off.trigger)
        assertFalse(p.armed)
        // 用户后来重新打开总开关但没启用 disAD 服务：仍不自动写回
        val on = p.step(snap(false, true, running = false), "轮询", true, true)
        assertFalse(on.trigger)
        assertFalse(p.armed)
        // 用户又手动启用 disAD → 重新武装，之后运行期间被移除才恢复
        val back = p.step(snap(true, true), "设置变更", true, true)
        assertFalse(back.trigger)
        assertTrue(p.armed)
        assertTrue(p.step(snap(false, true, running = false), "设置变更", true, true).trigger)
    }

    @Test
    fun requiresAutoEnabledAndShizukuReady() {
        val p1 = A11yRecoveryPolicy()
        p1.step(snap(true, true), "启动", autoEnabled = false, shizukuReady = true)
        assertFalse(
            p1.step(snap(false, true, false), "设置变更", autoEnabled = false, shizukuReady = true).trigger
        )

        val p2 = A11yRecoveryPolicy()
        p2.step(snap(true, true), "启动", autoEnabled = true, shizukuReady = false)
        assertFalse(
            p2.step(snap(false, true, false), "设置变更", autoEnabled = true, shizukuReady = false).trigger
        )

        val p3 = A11yRecoveryPolicy()
        p3.step(snap(true, true), "启动", autoEnabled = true, shizukuReady = true)
        assertTrue(
            p3.step(snap(false, true, false), "设置变更", autoEnabled = true, shizukuReady = true).trigger
        )
    }

    @Test
    fun listStillPresentButServiceNotRunningDoesNotTrigger() {
        val p = A11yRecoveryPolicy()
        p.step(snap(true, true, running = true), "启动", true, true)
        val d = p.step(snap(true, true, running = false), "解绑", true, true)
        assertFalse(d.trigger)
        assertNotNull(d.log)
        assertTrue(d.log!!.contains("running"))
    }

    @Test
    fun listRemovedWithoutPriorArmingDoesNothing() {
        val p = A11yRecoveryPolicy()
        // 自动写回开关关闭：启动时本服务没启用，不写回也不武装
        p.step(snap(false, true, running = false), "启动", autoEnabled = false, shizukuReady = true)
        val d = p.step(snap(false, true, running = false), "轮询", autoEnabled = false, shizukuReady = true)
        assertFalse(d.trigger)
    }
}
