package com.envi.wispr.cleanup

import java.util.LinkedHashMap
import java.util.regex.Pattern

/** Android always uses Unicode classes; the desktop JVM needs its supported flag for the same rules. */
private val unicodeClassFlag: Int = try {
    Pattern.compile("", Pattern.UNICODE_CHARACTER_CLASS)
    Pattern.UNICODE_CHARACTER_CLASS
} catch (_: IllegalArgumentException) {
    // Android's documented implementation rejects this flag because Unicode classes are always on.
    0
}

private const val MAX_CACHE_ENTRIES = 512

private data class RegexCacheKey(val pattern: String, val flags: Int)

private val regexCacheLock = Any()
private val regexCache = object : LinkedHashMap<RegexCacheKey, Regex>(256, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RegexCacheKey, Regex>?): Boolean =
        size > MAX_CACHE_ENTRIES
}

internal fun cleaningRegex(pattern: String, option: RegexOption? = null): Regex {
    val flags = unicodeClassFlag or (option?.value ?: 0) or if (option == RegexOption.IGNORE_CASE) Pattern.UNICODE_CASE else 0
    val key = RegexCacheKey(pattern, flags)
    synchronized(regexCacheLock) {
        regexCache[key]?.let { return it }
    }
    val compiled = Pattern.compile(pattern, flags).toRegex()
    return synchronized(regexCacheLock) {
        regexCache[key] ?: compiled.also { regexCache[key] = it }
    }
}
