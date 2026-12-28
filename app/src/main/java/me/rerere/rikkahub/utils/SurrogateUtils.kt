package me.rerere.rikkahub.utils

/**
 * 还原被 SQLite 吞掉的 JSON 结构字符（原因见 [replaceLoneSurrogates]）。
 *
 * 落单代理字符后面跟着 `"` 或 `\` 时，会被存成低位代理是 0xDC22 / 0xDC5C 的补充平面字符，
 * 这里把它们拆回 U+FFFD 加原字符。正常的 emoji（如 🐢 👜）也会落在这些码位上，
 * 所以只在 JSON 解析失败之后才调用。
 */
fun String.splitSqliteMergedSurrogates(): String {
    var builder: StringBuilder? = null
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            val swallowed = (this[i + 1].code and 0x3FF).toChar()
            if (swallowed == '"' || swallowed == '\\') {
                if (builder == null) builder = StringBuilder(length).append(this, 0, i)
                builder.append('�').append(swallowed)
            } else {
                builder?.append(c)?.append(this[i + 1])
            }
            i += 2
            continue
        }
        builder?.append(c)
        i++
    }
    return builder?.toString() ?: this
}
