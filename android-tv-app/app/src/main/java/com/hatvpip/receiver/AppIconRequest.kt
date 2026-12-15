package com.hatvpip.receiver

/** Limits for icon requests. No Android classes, so it runs in plain JVM unit tests. */
object AppIconRequest {
    const val DEFAULT_SIZE = 128
    const val MIN_SIZE = 48
    const val MAX_SIZE = 256

    /** Keeps one reply small enough for Home Assistant's short request timeout. */
    const val MAX_APPS = 40

    fun clampSize(requested: Int?): Int =
        (requested ?: DEFAULT_SIZE).coerceIn(MIN_SIZE, MAX_SIZE)

    /** Non-blank, de-duplicated, in order, and at most [MAX_APPS]. */
    fun cleanApps(requested: List<String>): List<String> =
        requested.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_APPS)
}
