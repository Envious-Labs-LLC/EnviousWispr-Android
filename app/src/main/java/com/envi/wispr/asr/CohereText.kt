package com.envi.wispr.asr

import java.io.ByteArrayOutputStream
import java.io.File

/** Cohere Transcribe token ids to text (#644). `pieces[id]` is the vocabulary piece; a special token is empty and writes nothing. */
internal class CohereText(private val pieces: List<String>) {
    /** Characters can span several byte pieces, so bytes are joined before they are read as UTF-8. */
    fun decode(tokens: List<Int>): String {
        val bytes = ByteArrayOutputStream()
        for (token in tokens) {
            val piece = pieces.getOrElse(token) { "" }
            val byte = BYTE_PIECE.matchEntire(piece)
            if (byte != null) bytes.write(byte.groupValues[1].toInt(16))
            else bytes.write(piece.replace('▁', ' ').toByteArray(Charsets.UTF_8))
        }
        return bytes.toByteArray().toString(Charsets.UTF_8).trim()
    }

    companion object {
        private val BYTE_PIECE = Regex("<0x([0-9A-F]{2})>")

        /** One piece per line, the line number being the id. Built by `scripts/eval/cohere/pack_vocab.py`. */
        fun read(file: File): CohereText = CohereText(file.readText(Charsets.UTF_8).removeSuffix("\n").split('\n'))

        /** Parts join with a space, except where either side is Chinese or Japanese writing, which uses none. */
        fun join(parts: List<String>): String {
            val out = StringBuilder()
            for (part in parts) {
                if (part.isEmpty()) continue
                if (out.isNotEmpty() && !unspaced(out.codePointBefore(out.length)) && !unspaced(part.codePointAt(0))) out.append(' ')
                out.append(part)
            }
            return out.toString()
        }

        internal fun unspaced(codePoint: Int): Boolean = when (Character.UnicodeScript.of(codePoint)) {
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
            // CJK punctuation and the full-width forms that belong to no one script.
            else -> codePoint in 0x3001..0x303F || codePoint == 0x30FC || codePoint in 0xFF01..0xFF65
        }
    }
}
