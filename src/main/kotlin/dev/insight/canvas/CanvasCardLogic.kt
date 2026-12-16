package dev.insight.canvas

/** The message key of the usages menu entry: search, retry after a failure, or show or hide the loaded list. */
internal fun usagesActionKey(
    loaded: Boolean,
    listVisible: Boolean,
): String =
    when {
        loaded -> if (listVisible) "canvas.card.usages.hide" else "canvas.card.usages.show"
        listVisible -> "canvas.card.usages.retry"
        else -> "canvas.card.usages.find"
    }

internal fun usagesFailureText(failure: Throwable) = "Unable to find usages: ${failure.message ?: failure.javaClass.simpleName}"

/** The heading of a finished usage search. */
internal fun usagesHeadline(found: CanvasUsageSearch) = if (found.usages.isEmpty()) "No project usages found." else canvasUsedByTitle(found)

/** The label of the link that opens every file of a usage search at once; null when there is only one file to open. */
internal fun usagesOpenAllText(files: List<CanvasUsageFile>) = if (files.size > 1) "Open all ${files.size} files" else null

internal fun usagesTruncatedText(found: CanvasUsageSearch) = "More usages exist; showing ${found.usages.size} sites."

/** What a file's row says besides its name: its counts, then its directory when it has one. */
internal fun usageFileDetail(file: CanvasUsageFile) =
    file.detail +
        file.directory
            .takeIf { it.isNotEmpty() }
            ?.let { " · $it" }
            .orEmpty()

/**
 * Estimates where [anchorLine] is in a card whose source is folded away, from its line among [text]'s lines (the
 * first of which is [firstLine]) spread evenly over the body at [bodyTop] of [bodyHeight].
 */
internal fun hibernatedAnchorY(
    text: String,
    firstLine: Int,
    anchorLine: Int,
    bodyTop: Int,
    bodyHeight: Int,
): Int {
    val totalLines = (text.count { it == '\n' } + 1).coerceAtLeast(1)
    val relLine = (anchorLine - firstLine).coerceIn(0, totalLines - 1)
    return bodyTop + (bodyHeight.toDouble() * (relLine + 0.5) / totalLines).toInt()
}
