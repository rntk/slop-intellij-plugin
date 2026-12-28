package dev.insight.diff

/** The review's viewed marks as a view reads and changes them; the host tells every view when they change. */
internal class ViewedMarks(
    val isViewed: (String) -> Boolean,
    private val setViewed: (List<String>, Boolean) -> Unit,
) {
    fun toggle(path: String) = setViewed(listOf(path), !isViewed(path))

    fun allViewed(paths: Collection<String>): Boolean = paths.isNotEmpty() && paths.all(isViewed)

    /** Marks [paths] as viewed, or as unviewed when all are. */
    fun toggleAll(paths: Collection<String>) = setViewed(paths.toList(), !allViewed(paths))
}
