package com.singtun.android.util

/**
 * Mirrors sing-box/log/level.go numeric levels (0=panic .. 6=trace).
 */
object SingTunLogFilter {
    const val LEVEL_PANIC = 0
    const val LEVEL_FATAL = 1
    const val LEVEL_ERROR = 2
    const val LEVEL_WARN = 3
    const val LEVEL_INFO = 4
    const val LEVEL_DEBUG = 5
    const val LEVEL_TRACE = 6

    private val ansiRegex = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")

    fun sanitize(rawMessage: String): String =
        ansiRegex.replace(rawMessage, "").trimEnd()

    fun shouldInclude(entryLevel: Int, maxAllowedLevel: Int = LEVEL_WARN): Boolean {
        val boundedMax = maxAllowedLevel.coerceIn(LEVEL_PANIC, LEVEL_TRACE)
        return entryLevel in LEVEL_PANIC..boundedMax
    }
}
