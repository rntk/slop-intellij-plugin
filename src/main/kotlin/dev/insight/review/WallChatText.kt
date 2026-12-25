package dev.insight.review

/** A chat window's accessible title, context tooltip, input placeholder, and action tips. */
internal data class WallChatText(
    val title: String,
    val titleTooltip: String,
    val placeholder: String,
    val historyTooltip: String,
    val newChatTooltip: String,
)
