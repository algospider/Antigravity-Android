package dev.antigravity.mobile.kernel.tools

/**
 * Exact Kotlin port of gemini-cli `omissionPlaceholderDetector.ts`: catches shorthand placeholders like `// rest of
 * methods ...`, `(unchanged code ...)`, etc.
 */
object OmissionPlaceholderDetector {
    private val OMITTED_PREFIXES =
        setOf(
            "rest of",
            "rest of method",
            "rest of methods",
            "rest of code",
            "unchanged code",
            "unchanged method",
            "unchanged methods",
        )

    fun detect(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val matches = mutableListOf<String>()
        for (rawLine in text.replace("\r\n", "\n").lineSequence()) {
            normalizePlaceholder(rawLine)?.let { matches.add(it) }
        }
        return matches
    }

    private fun normalizePlaceholder(line: String): String? {
        var text = line.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("//")) text = text.removePrefix("//").trim()
        if (text.startsWith("#")) text = text.removePrefix("#").trim()
        if (text.startsWith("(") && text.endsWith(")")) {
            text = text.substring(1, text.length - 1).trim()
        }
        val ellipsisIdx = text.indexOf("...")
        if (ellipsisIdx < 0) return null
        val prefix =
            text
                .substring(0, ellipsisIdx)
                .trim()
                .lowercase()
                .split(Regex("""\s+"""))
                .filter { it.isNotEmpty() }
                .joinToString(" ")
        val suffix = text.substring(ellipsisIdx + 3).trim()
        if (prefix !in OMITTED_PREFIXES) return null
        if (suffix.isNotEmpty() && suffix.any { it != '.' }) return null
        return "$prefix ..."
    }
}
