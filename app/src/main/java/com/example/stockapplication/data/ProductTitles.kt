package com.example.stockapplication.data

/**
 * Product titles always begin with an uppercase first character (accent-aware, code-point safe).
 * Existing hub rows keep their stored text; displays and new saves use this rule.
 */
fun capitalizeProductTitle(raw: String): String {
    val trimmed = raw.trimStart()
    if (trimmed.isEmpty()) return ""
    var i = 0
    while (i < trimmed.length) {
        val cp = trimmed.codePointAt(i)
        if (Character.isLetter(cp)) {
            val upper = String(Character.toChars(Character.toUpperCase(cp)))
            return trimmed.substring(0, i) + upper + trimmed.substring(i + Character.charCount(cp))
        }
        i += Character.charCount(cp)
    }
    return trimmed
}
