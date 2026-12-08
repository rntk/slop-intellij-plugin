package dev.insight.canvas

/** Index to select after the list is rebuilt: the previously selected session if still listed, else the first; -1 for none. */
internal fun selectionIndexAfterFilter(
    ids: List<String>,
    selectedId: String?,
): Int = ids.indexOf(selectedId).takeIf { it >= 0 } ?: if (ids.isNotEmpty()) 0 else -1

internal fun sessionsEmptyText(anySaved: Boolean) = if (anySaved) "No matching file names" else "No saved canvas sessions"

internal fun sessionsStatusText(
    shown: Int,
    total: Int,
) = "$shown of $total sessions"

internal fun sessionSourceUnavailableText(rootPath: String) = "Session source is no longer available: $rootPath"
