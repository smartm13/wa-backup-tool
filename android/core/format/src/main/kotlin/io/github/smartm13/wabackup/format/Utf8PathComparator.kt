package io.github.smartm13.wabackup.format

/**
 * Orders strings by unsigned UTF-8 bytes, which equals Unicode code-point order. That is the order
 * of Python's `sorted()` and of SQLite's default BINARY collation (`ORDER BY rel_path ASC`).
 *
 * Kotlin's natural `String` order compares UTF-16 units and would put emoji (surrogate pairs,
 * 0xD800-0xDFFF) before characters in U+E000-U+FFFF. Rotating that range fixes the order without
 * encoding either string.
 */
object Utf8PathComparator : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        val limit = minOf(a.length, b.length)
        for (i in 0 until limit) {
            val ca = a[i].code
            val cb = b[i].code
            if (ca != cb) return codePointRank(ca) - codePointRank(cb)
        }
        return a.length - b.length
    }

    private fun codePointRank(utf16Unit: Int): Int = when {
        utf16Unit < 0xD800 -> utf16Unit
        utf16Unit < 0xE000 -> utf16Unit + 0x2000 // surrogates sort after the whole BMP
        else -> utf16Unit - 0x800
    }
}
