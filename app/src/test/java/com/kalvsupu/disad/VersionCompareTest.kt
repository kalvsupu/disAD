package com.kalvsupu.disad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionCompareTest {

    @Test
    fun stableOrdering() {
        assertTrue(VersionCompare.isNewer("2.7.2", "2.7.1"))
        assertTrue(VersionCompare.isNewer("2.7.10", "2.7.9"))
        assertFalse(VersionCompare.isNewer("2.7.2", "2.7.2"))
        assertFalse(VersionCompare.isNewer("2.7.1", "2.7.2"))
    }

    @Test
    fun prefixesAndBuildMetadata() {
        assertTrue(VersionCompare.isNewer("v2.7.3", "2.7.2"))
        assertTrue(VersionCompare.isNewer("V2.7.3", "v2.7.2"))
        assertEquals(0, VersionCompare.compare("2.7.2+build.5", "2.7.2"))
        assertEquals(0, VersionCompare.compare("2.7", "2.7.0"))
    }

    @Test
    fun releaseRcBetaOrdering() {
        assertTrue(VersionCompare.isNewer("2.7.2", "2.7.2-rc.1"))
        assertFalse(VersionCompare.isNewer("2.7.2-rc.1", "2.7.2"))
        assertTrue(VersionCompare.isNewer("2.7.2-rc.1", "2.7.2-beta.2"))
        assertTrue(VersionCompare.isNewer("2.7.2-beta.2", "2.7.2-beta.1"))
        assertTrue(VersionCompare.isNewer("2.7.2-beta.10", "2.7.2-beta.2"))
        assertTrue(VersionCompare.isNewer("2.7.2-beta.1", "2.7.2-beta"))
        assertTrue(VersionCompare.isNewer("2.7.3-beta.1", "2.7.2"))
        assertFalse(VersionCompare.isNewer("2.7.2-rc.1", "2.7.2-rc.2"))
    }

    @Test
    fun prereleaseWithoutHyphen() {
        assertTrue(VersionCompare.isNewer("2.7.2beta2", "2.7.2beta1"))
        assertTrue(VersionCompare.isNewer("2.7.2beta10", "2.7.2beta2"))
        assertFalse(VersionCompare.isNewer("2.7.2beta1", "2.7.2"))
        assertTrue(VersionCompare.isNewer("2.7.2", "2.7.2beta1"))
        assertTrue(VersionCompare.isNewer("2.7.2rc1", "2.7.2beta3"))
    }

    @Test
    fun invalidVersionsDoNotNotify() {
        assertFalse(VersionCompare.isNewer("unknown", "2.7.2"))
        assertFalse(VersionCompare.isNewer("2.7.2", ""))
        assertFalse(VersionCompare.isNewer("", "2.7.2"))
        assertNull(VersionCompare.compare("v", "2.7.2"))
        assertNull(VersionCompare.compare("2.7.2", null))
        assertNull(VersionCompare.compare(null, null))
    }
}
