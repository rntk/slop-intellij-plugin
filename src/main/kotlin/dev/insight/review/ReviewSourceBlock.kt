package dev.insight.review

import dev.insight.agent.SourceSide
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource

/** One-based inclusive coordinates in an immutable side of the review snapshot. */
data class ReviewSourceRange(
    val path: String,
    val startLine: Int,
    val endLine: Int,
    val side: SourceSide = SourceSide.AFTER,
)

/** The whole file behind a source block, read only when the user navigates from it. Implementations compare by the file version they read, so blocks stay comparable. */
fun interface SourceFullText {
    fun read(): String?

    /** Whether this is the text of [source], told without reading either; null when only comparing the texts can tell. */
    fun isOf(source: ReviewSource): Boolean? = null

    companion object {
        /** Text the caller already holds, such as a preview of an open file. */
        fun of(text: String): SourceFullText = HeldFullText(text)
    }
}

private data class HeldFullText(
    val text: String,
) : SourceFullText {
    override fun read(): String = text
}

data class ReviewSourceBlock(
    val range: ReviewSourceRange,
    val text: String,
    /** The original file context for navigation, including content outside the displayed lines; read on demand. */
    val fullText: SourceFullText? = null,
    val absolutePath: String? = null,
    val sourcePath: String = range.path,
    val reviewFile: ReviewFile? = null,
) {
    internal val key get() = ReviewNoteKey(listOf(range.path), null, range)
}
