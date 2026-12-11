package dev.insight.review

internal val PATCH_HUNK_HEADER = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")

internal enum class PatchLineKind { CONTEXT, ADDED, REMOVED, HUNK, NOTE }

internal fun patchBodyLineKind(
    inHunk: Boolean,
    first: Char?,
): PatchLineKind =
    when {
        !inHunk || first == '[' || first == '\\' -> PatchLineKind.NOTE
        first == '+' -> PatchLineKind.ADDED
        first == '-' -> PatchLineKind.REMOVED
        else -> PatchLineKind.CONTEXT
    }

/** Added and removed line counts of a single file's unified [patch], ignoring its file and hunk headers. */
internal fun patchLineCounts(patch: String): Pair<Int, Int> {
    var added = 0
    var removed = 0
    var inHunk = false
    for (line in patch.splitToSequence('\n')) {
        if (!inHunk && PATCH_HUNK_HEADER.containsMatchIn(line)) inHunk = true
        when (patchBodyLineKind(inHunk, line.firstOrNull())) {
            PatchLineKind.ADDED -> added++
            PatchLineKind.REMOVED -> removed++
            else -> Unit
        }
    }
    return added to removed
}
