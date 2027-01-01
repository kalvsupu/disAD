package com.kalvsupu.disad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuWriteBackRulesTest {

    @Test
    fun prerequisites() {
        assertEquals("未安装 Shizuku", ShizukuWriteBackRules.prerequisiteError(false, false, false))
        val notRunning = ShizukuWriteBackRules.prerequisiteError(true, false, false)
        assertTrue(notRunning != null && notRunning.contains("未运行"))
        val notAuthorized = ShizukuWriteBackRules.prerequisiteError(true, true, false)
        assertTrue(notAuthorized != null && notAuthorized.contains("未授权"))
        assertNull(ShizukuWriteBackRules.prerequisiteError(true, true, true))
    }

    @Test
    fun shellExitZeroDoesNotMeanRecovered() {
        // 只看重新读取到的系统状态，不看 shell 退出码
        assertFalse(ShizukuWriteBackRules.stateRecovered(listedAfter = false, globalAfter = true))
        assertFalse(ShizukuWriteBackRules.stateRecovered(listedAfter = true, globalAfter = false))
        assertFalse(ShizukuWriteBackRules.stateRecovered(listedAfter = false, globalAfter = false))
        assertTrue(ShizukuWriteBackRules.stateRecovered(listedAfter = true, globalAfter = true))
    }
}
