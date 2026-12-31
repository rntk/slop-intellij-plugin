package dev.insight.diff.walk.ui

import com.intellij.util.ui.JBUI

/** What a hunk card's open summary shows: its text with links once they are resolved, its plain text until then, or that it is being written. */
internal sealed interface WalkSummaryText {
    data class Linked(
        val content: WalkNoteContent,
    ) : WalkSummaryText

    data class Plain(
        val markdown: String,
    ) : WalkSummaryText

    data object Pending : WalkSummaryText
}

/**
 * Where a hunk card's parts are, from its top and in canvas pixels at 100%: its title, place, caption, summary, rows and chips,
 * one below the other. The card is measured and painted from the same layout. The [caption] and the [summary] take no room when null.
 */
internal class WalkHunkLayout(
    private val metrics: WalkCardMetrics,
    val rows: WalkHunkRows,
    val caption: WalkCaption? = null,
    val summary: WalkSummaryText? = null,
    /** Only the title and place, as the skim column folds a card. */
    val folded: Boolean = false,
) {
    val titleTop = metrics.pad
    val placeTop = titleTop + metrics.title

    val captionTop = placeTop + metrics.place
    val captionTextTop = captionTop + CAPTION_PADDING
    val captionLines: List<String> =
        caption
            ?.let { metrics.wrap("${it.lead}  ${it.text}", metrics.width - 2 * metrics.pad - JBUI.scale(12), CAPTION_LINES) }
            .orEmpty()

    /** The caption's coloured box, without the gap below it. */
    val captionBoxHeight = if (caption == null) 0 else 2 * CAPTION_PADDING + captionLines.size * metrics.ui.height

    val summaryTop = captionTop + if (caption == null) 0 else captionBoxHeight + BAND_GAP
    val summaryTextTop = summaryTop + SUMMARY_PADDING

    /** The summary's coloured box, without the gap below it; 0 when the summary has no text to show. */
    val summaryBoxHeight: Int =
        summaryLineCount(metrics.width - 2 * metrics.pad - JBUI.scale(8)).let {
            if (it == 0) 0 else 2 * SUMMARY_PADDING + it * metrics.ui.height
        }

    val rowsTop = summaryTop + if (summaryBoxHeight == 0) 0 else summaryBoxHeight + BAND_GAP
    val chipsTop = rowsTop + (rows.count + if (rows.clipped) 1 else 0) * metrics.line + JBUI.scale(6)
    val headerHeight = captionTop
    val size = WalkSize(metrics.width, if (folded) headerHeight + JBUI.scale(4) else chipsTop + metrics.chips + metrics.pad)

    /**
     * The lines the summary takes when wrapped [textWidth] wide. The box is sized for the measured width, while the text is
     * painted to the placed card's edges: at a fractional scale, or on a card placed before a font change, those differ.
     */
    fun summaryLineCount(textWidth: Int): Int =
        when (summary) {
            is WalkSummaryText.Linked -> metrics.linkedWrap(summary.content.text, textWidth).size
            is WalkSummaryText.Plain -> metrics.wrap(summary.markdown, textWidth, plain = true).size
            WalkSummaryText.Pending -> 1
            null -> 0
        }

    private companion object {
        /** Lines of a card caption before it is cut; the tooltip and chats keep the whole note. */
        const val CAPTION_LINES = 3
        val CAPTION_PADDING get() = JBUI.scale(5)
        val SUMMARY_PADDING get() = JBUI.scale(6)
        val BAND_GAP get() = JBUI.scale(4)
    }
}

/**
 * Where a note card's parts are, from its top and in canvas pixels at 100%, on a card of [size]: its title, its text and, at the
 * bottom, its chip. A card is measured with [of] and painted at the size it was placed with, which its text may have outgrown since.
 */
internal class WalkNoteLayout(
    private val metrics: WalkCardMetrics,
    val size: WalkSize,
) {
    val titleTop = metrics.pad
    val textTop = titleTop + metrics.title
    val chipTop = size.height - metrics.pad - metrics.chips + JBUI.scale(4)

    /** The text lines the card has room for. */
    val maxLines =
        ((size.height - metrics.pad * 2 - metrics.title - metrics.chips - JBUI.scale(4)) / metrics.ui.height).coerceAtLeast(1)

    /** [explanation] as plain text, cut to the lines the card has room for. */
    fun lines(explanation: String): List<String> = plainLines(metrics, explanation, maxLines)

    companion object {
        /** Lines of an explanation a new note card makes room for. */
        private const val NOTE_LINES = 12

        /** The layout of a card sized for [explanation], or for its [content] once links are resolved; at least one line. */
        fun of(
            metrics: WalkCardMetrics,
            explanation: String,
            content: WalkNoteContent? = null,
            maxLines: Int = NOTE_LINES,
        ): WalkNoteLayout {
            val needed =
                if (content == null) {
                    plainLines(metrics, explanation, maxLines).size
                } else {
                    metrics.linkedWrap(content.text, metrics.width - 2 * metrics.pad).size
                }
            val lines = needed.coerceIn(1, maxLines)
            val height = metrics.pad + metrics.title + lines * metrics.ui.height + JBUI.scale(4) + metrics.chips + metrics.pad
            return WalkNoteLayout(metrics, WalkSize(metrics.width, height))
        }

        private fun plainLines(
            metrics: WalkCardMetrics,
            explanation: String,
            maxLines: Int,
        ): List<String> = metrics.wrap(explanation, metrics.width - 2 * metrics.pad, maxLines, plain = true)
    }
}
