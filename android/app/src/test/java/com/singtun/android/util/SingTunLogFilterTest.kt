package com.singtun.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingTunLogFilterTest {

    @Test
    fun warnLevelDropsTraceDebugInfoAndKeepsWarnAndAbove() {
        assertTrue(SingTunLogFilter.shouldInclude(SingTunLogFilter.LEVEL_PANIC, SingTunLogFilter.LEVEL_WARN))
        assertTrue(SingTunLogFilter.shouldInclude(SingTunLogFilter.LEVEL_FATAL, SingTunLogFilter.LEVEL_WARN))
        assertTrue(SingTunLogFilter.shouldInclude(SingTunLogFilter.LEVEL_ERROR, SingTunLogFilter.LEVEL_WARN))
        assertTrue(SingTunLogFilter.shouldInclude(SingTunLogFilter.LEVEL_WARN, SingTunLogFilter.LEVEL_WARN))

        assertFalse(SingTunLogFilter.shouldInclude(SingTunLogFilter.LEVEL_INFO, SingTunLogFilter.LEVEL_WARN))
        assertFalse(SingTunLogFilter.shouldInclude(SingTunLogFilter.LEVEL_DEBUG, SingTunLogFilter.LEVEL_WARN))
        assertFalse(SingTunLogFilter.shouldInclude(SingTunLogFilter.LEVEL_TRACE, SingTunLogFilter.LEVEL_WARN))
    }

    @Test
    fun sanitizeStripsAnsiEscapeCodesAndTrailingWhitespace() {
        val raw = "\u001B[33mWARN[0001]\u001B[0m connection failed  \n"
        assertEquals("WARN[0001] connection failed", SingTunLogFilter.sanitize(raw))
    }
}
