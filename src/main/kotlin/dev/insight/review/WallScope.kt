package dev.insight.review

/** The files a wall shows: [paths] in their order, or every file of its review when null, under [title]. */
data class WallScope(
    val paths: List<String>?,
    val title: String,
)
