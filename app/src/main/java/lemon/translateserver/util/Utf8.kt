package lemon.translateserver.util

/**
 * Turns a stream of raw UTF-8 chunks into text without ever splitting a
 * multi-byte character.
 *
 * A tokenizer hands out byte pieces that can end anywhere: one token may hold
 * the first two bytes of "日" and the next token the third. Decoding each piece
 * on its own would produce a replacement character and corrupt the translation,
 * so bytes that do not yet form a complete code point stay buffered until the
 * next piece arrives.
 */
class Utf8StreamDecoder {
    private var pending = ByteArray(0)

    fun feed(bytes: ByteArray): String = feed(bytes, 0, bytes.size)

    fun feed(bytes: ByteArray, offset: Int, length: Int): String {
        if (length <= 0) return ""
        val data = if (pending.isEmpty()) {
            bytes.copyOfRange(offset, offset + length)
        } else {
            ByteArray(pending.size + length).also {
                System.arraycopy(pending, 0, it, 0, pending.size)
                System.arraycopy(bytes, offset, it, pending.size, length)
            }
        }

        val out = StringBuilder(data.size)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            if (b0 < 0x80) {
                out.append(b0.toChar())
                i += 1
                continue
            }
            val needed: Int
            var codePoint: Int
            when {
                b0 in 0xC2..0xDF -> { needed = 2; codePoint = b0 and 0x1F }
                b0 in 0xE0..0xEF -> { needed = 3; codePoint = b0 and 0x0F }
                b0 in 0xF0..0xF4 -> { needed = 4; codePoint = b0 and 0x07 }
                else -> {
                    // 0x80..0xC1 and 0xF5..0xFF can never start a valid sequence.
                    out.append('\uFFFD')
                    i += 1
                    continue
                }
            }
            if (i + needed > data.size) break // Incomplete sequence at the end: wait for more bytes.
            var valid = true
            for (k in 1 until needed) {
                val b = data[i + k].toInt() and 0xFF
                if (b !in 0x80..0xBF) { valid = false; break }
                codePoint = (codePoint shl 6) or (b and 0x3F)
            }
            if (!valid) {
                out.append('\uFFFD')
                i += 1
                continue
            }
            // Reject overlong forms and UTF-16 surrogates.
            val minimum = when (needed) {
                2 -> 0x80
                3 -> 0x800
                else -> 0x10000
            }
            if (codePoint < minimum || codePoint in 0xD800..0xDFFF || codePoint > 0x10FFFF) {
                out.append('\uFFFD')
                i += 1
                continue
            }
            out.appendCodePoint(codePoint)
            i += needed
        }

        pending = if (i < data.size) data.copyOfRange(i, data.size) else ByteArray(0)
        return out.toString()
    }

    /** Flushes whatever is left at end of stream. Valid streams leave nothing. */
    fun finish(): String {
        if (pending.isEmpty()) return ""
        pending = ByteArray(0)
        return "\uFFFD"
    }
}

/** Escapes a piece of text for inclusion between JSON string quotes. */
fun jsonEscape(text: String): String {
    val out = StringBuilder(text.length + 8)
    for (ch in text) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            else -> if (ch < ' ') {
                out.append("\\u")
                out.append(ch.code.toString(16).padStart(4, '0'))
            } else {
                out.append(ch)
            }
        }
    }
    return out.toString()
}
