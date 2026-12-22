package dev.insight.review

internal const val DEFAULT_GAP_MAX_LINES = 200

private val TRIVIAL_PREFIXES = listOf("import ", "package ", "using ", "#include", "require(", "//", "/*", "#!", "@file:")

/** Matches up to the `import` keyword, so a parenthesized list may continue on later lines. */
private val PYTHON_FROM_IMPORT =
    Regex(
        """^from\s+(?:(?:\.\s*)*[\p{L}\p{N}_]+(?:\s*\.\s*[\p{L}\p{N}_]+)*|\.(?:\s*\.)*)\s+import(?=[\s(*\\]|$)""",
    )

/** A line with no behaviour of its own: blank, punctuation only, an import or package line, or a comment. */
internal fun isTrivialSourceLine(
    line: String,
    sourcePath: String = "",
): Boolean = isTrivialSourceLine(line, hasPythonExtension(sourcePath))

private fun hasPythonExtension(path: String): Boolean = path.endsWith(".py", ignoreCase = true) || path.endsWith(".pyi", ignoreCase = true)

private fun isTrivialSourceLine(
    line: String,
    python: Boolean,
): Boolean {
    val text = line.trim()
    return text.isEmpty() ||
        text.all { it in "{}()[];,." } ||
        (python && text.startsWith('#')) ||
        TRIVIAL_PREFIXES.any { text.startsWith(it) } ||
        isCommentContinuation(text) ||
        (text.startsWith("from ") && PYTHON_FROM_IMPORT.containsMatchIn(text))
}

/** A block comment's `*` line, its end or a row of asterisks, as opposed to a pointer write such as `*p = value`. */
private fun isCommentContinuation(text: String): Boolean {
    if (!text.startsWith('*')) return false
    val next = text.firstOrNull { it != '*' }
    return next == null || next == '/' || next.isWhitespace()
}

/**
 * Finds uncovered line ranges within [bounds] outside [occupied] that contain at least [minSignificantLines]
 * non-trivial lines not in [ignoredLines]. [splitBefore] starts a new uncovered range at each specified line.
 * Each qualifying range is trimmed and split into chunks of at most [maxLines]. Trivial edges are trimmed
 * from each chunk, and chunks without significant lines are omitted.
 */
internal fun findSourceGaps(
    lines: List<String>,
    occupied: List<IntRange>,
    bounds: IntRange = 1..lines.size,
    ignoredLines: Set<Int> = emptySet(),
    minSignificantLines: Int = 1,
    maxLines: Int = DEFAULT_GAP_MAX_LINES,
    sourcePath: String = "",
    splitBefore: Set<Int> = emptySet(),
): List<IntRange> {
    if (lines.isEmpty() || bounds.isEmpty()) return emptyList()
    val low = bounds.first.coerceAtLeast(1)
    val high = bounds.last.coerceAtMost(lines.size)
    if (low > high) return emptyList()

    val mergedOccupied = mutableListOf<IntRange>()
    val clamped =
        occupied
            .asSequence()
            .filterNot { it.isEmpty() }
            .mapNotNull { range ->
                val first = maxOf(range.first, low)
                val last = minOf(range.last, high)
                if (first <= last) first..last else null
            }.sortedWith(compareBy({ it.first }, { it.last }))
    for (range in clamped) {
        val last = mergedOccupied.lastOrNull()
        if (last != null && range.first <= last.last + 1) {
            mergedOccupied[mergedOccupied.lastIndex] = last.first..maxOf(last.last, range.last)
        } else {
            mergedOccupied += range
        }
    }

    val uncovered = mutableListOf<IntRange>()
    val boundaries = splitBefore.sorted()
    var boundaryIndex = 0

    fun addUncovered(
        first: Int,
        last: Int,
    ) {
        var start = first
        while (boundaryIndex < boundaries.size && boundaries[boundaryIndex] <= last) {
            val boundary = boundaries[boundaryIndex++]
            if (boundary > start) {
                uncovered += start until boundary
                start = boundary
            }
        }
        uncovered += start..last
    }

    var next = low
    for (occ in mergedOccupied) {
        if (next < occ.first) addUncovered(next, occ.first - 1)
        next = occ.last + 1
    }
    if (next <= high) addUncovered(next, high)

    val chunkLimit = maxLines.coerceAtLeast(1)
    val python = hasPythonExtension(sourcePath)
    val result = mutableListOf<IntRange>()
    for (range in uncovered) {
        val trivial = BooleanArray(range.last - range.first + 1) { isTrivialSourceLine(lines[range.first - 1 + it], python) }

        fun isTrivial(row: Int): Boolean = trivial[row - range.first]

        fun isSignificant(row: Int): Boolean = !isTrivial(row) && row !in ignoredLines

        val significant = range.count { isSignificant(it) }
        if (significant < minSignificantLines) continue
        val first = range.firstOrNull { !isTrivial(it) } ?: continue
        val last = range.last { !isTrivial(it) }
        var start = first
        while (start <= last) {
            val end = start + minOf(chunkLimit - 1, last - start)
            val chunk = start..end
            if (chunk.any { isSignificant(it) }) {
                result += chunk.first { !isTrivial(it) }..chunk.last { !isTrivial(it) }
            }
            if (end == last) break
            start = end + 1
        }
    }
    return result
}
