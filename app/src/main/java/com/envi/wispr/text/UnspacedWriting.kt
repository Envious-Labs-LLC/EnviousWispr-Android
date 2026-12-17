package com.envi.wispr.text

/** Chinese and Japanese writing, which puts no space between words or sentences (#644). */
internal object UnspacedWriting {
    fun contains(codePoint: Int): Boolean = when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        // CJK punctuation and the full-width forms that belong to no one script.
        else -> codePoint in 0x3001..0x303F || codePoint == 0x30FC || codePoint in 0xFF01..0xFF65
    }

    fun startsAt(text: CharSequence): Boolean = text.isNotEmpty() && contains(Character.codePointAt(text, 0))

    fun endsAt(text: CharSequence): Boolean = text.isNotEmpty() && contains(Character.codePointBefore(text, text.length))
}
