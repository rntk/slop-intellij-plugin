package dev.insight.review

internal fun numberedCode(
    code: String,
    startLine: Int = 1,
    maxChars: Int,
): String {
    val lines = code.split('\n')
    val lastLine = startLine + (lines.size - 1).coerceAtLeast(0)
    val width = lastLine.toString().length
    val out = StringBuilder()
    for ((index, line) in lines.withIndex()) {
        val formatted = "${(startLine + index).toString().padStart(width)} | $line"
        if (out.isNotEmpty() && out.length + formatted.length + 1 > maxChars) {
            out.append("\n… (cut at line ${startLine + index})")
            break
        }
        if (out.isNotEmpty()) out.append('\n')
        out.append(formatted.take(maxChars))
    }
    return out.toString()
}
