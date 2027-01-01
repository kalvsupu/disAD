package com.kalvsupu.disad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class UpdateCheckCoreTest {

    private class Rec {
        var lastAt = -1L
        var lastOk: Boolean? = null
        var latest: String? = null
        val notified = ArrayList<String>()
        var errors = 0
    }

    private fun core(
        rec: Rec,
        fetch: () -> String? = { "v2.7.3" },
        local: () -> String? = { "2.7.2" },
        now: () -> Long = { 1_000L },
        skipped: String? = null
    ) = UpdateCheckCore(
        fetchTag = fetch,
        localVersion = local,
        now = now,
        saveLastCheckAt = { rec.lastAt = it },
        saveLastOk = { rec.lastOk = it },
        saveLatestTag = { rec.latest = it },
        notifyNewVersion = { t, l -> rec.notified.add("$t/$l") },
        isSkipped = { t -> skipped != null && t == skipped },
        onError = { _, _ -> rec.errors++ }
    )

    @Test
    fun networkFailureStillRecordsCheckTime() {
        val rec = Rec()
        val c = core(rec, fetch = { throw IOException("no network") })
        val msg = c.execute(false)
        assertTrue(msg.startsWith("检查失败"))
        assertEquals(1_000L, rec.lastAt)
        assertEquals(false, rec.lastOk)
        assertNull(rec.latest)
        assertTrue(rec.notified.isEmpty())
        assertEquals(1, rec.errors)
    }

    @Test
    fun newerVersionNotifiesOnAutoCheck() {
        val rec = Rec()
        val msg = core(rec).execute(false)
        assertEquals("发现新版本 v2.7.3（当前 v2.7.2）", msg)
        assertEquals(1_000L, rec.lastAt)
        assertEquals(true, rec.lastOk)
        assertEquals("v2.7.3", rec.latest)
        assertEquals(listOf("v2.7.3/2.7.2"), rec.notified)
    }

    @Test
    fun newerVersionDoesNotNotifyOnManualCheck() {
        val rec = Rec()
        val msg = core(rec).execute(true)
        assertEquals("发现新版本 v2.7.3（当前 v2.7.2）", msg)
        assertTrue(rec.notified.isEmpty())
    }

    @Test
    fun upToDateRecordsSuccess() {
        val rec = Rec()
        val msg = core(rec, fetch = { "v2.7.2" }).execute(false)
        assertEquals("已是最新 v2.7.2", msg)
        assertEquals(true, rec.lastOk)
        assertEquals(1_000L, rec.lastAt)
        assertTrue(rec.notified.isEmpty())
    }

    @Test
    fun localVersionFailureSkipsCompareAndNotify() {
        val rec = Rec()
        val msg = core(rec, local = { null }).execute(false)
        assertTrue(msg.contains("跳过比较"))
        assertTrue(rec.notified.isEmpty())
        assertEquals(1_000L, rec.lastAt)
        assertEquals("v2.7.3", rec.latest)
    }

    @Test
    fun unparseableRemoteSkipsCompare() {
        val rec = Rec()
        val msg = core(rec, fetch = { "nightly" }).execute(false)
        assertTrue(msg.contains("跳过比较"))
        assertTrue(rec.notified.isEmpty())
        assertEquals(1_000L, rec.lastAt)
        assertEquals(false, rec.lastOk)
    }

    @Test
    fun blankTagTreatedAsFailure() {
        val rec = Rec()
        val msg = core(rec, fetch = { "  " }).execute(false)
        assertEquals("没读到版本号", msg)
        assertEquals(false, rec.lastOk)
        assertEquals(1_000L, rec.lastAt)
    }

    @Test
    fun concurrentCallsRejectedByAtomicLock() {
        val rec = Rec()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fetchCount = AtomicInteger(0)
        val c = UpdateCheckCore(
            fetchTag = {
                fetchCount.incrementAndGet()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                "v2.7.3"
            },
            localVersion = { "2.7.2" },
            now = { 1_000L },
            saveLastCheckAt = { rec.lastAt = it },
            saveLastOk = { rec.lastOk = it },
            saveLatestTag = { rec.latest = it },
            notifyNewVersion = { t, l -> rec.notified.add("$t/$l") }
        )
        var first: UpdateCheckCore.Outcome? = null
        val worker = Thread { first = c.tryCheck(false) }
        worker.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // 第二次并发调用立刻被拒绝，不排队、不发第二个请求
        val second = c.tryCheck(true)
        assertFalse(second.ran)
        assertEquals("上一次检查还没结束", second.message)
        assertFalse(c.tryAcquire())
        release.countDown()
        worker.join(5_000)
        assertTrue(first!!.ran)
        assertEquals(1, fetchCount.get())
        // 释放后可以再次拿锁
        assertTrue(c.tryAcquire())
        c.release()
    }

    @Test
    fun skippedVersionIsNotNotified() {
        val rec = Rec()
        val msg = core(rec, skipped = "v2.7.3").execute(false)
        assertEquals("发现新版本 v2.7.3（当前 v2.7.2）", msg)
        assertTrue(rec.notified.isEmpty())
        assertEquals(true, rec.lastOk)
        assertEquals("v2.7.3", rec.latest)
        // 更高版本仍会提醒
        val rec2 = Rec()
        core(rec2, fetch = { "v2.7.4" }, skipped = "v2.7.3").execute(false)
        assertEquals(listOf("v2.7.4/2.7.2"), rec2.notified)
    }
}
