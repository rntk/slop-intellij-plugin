package dev.insight.review.ui

import com.intellij.ui.DocumentAdapter
import javax.swing.JComponent
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** A kind of source in the Start page's list; picking it also picks the review, as each belongs to one panel. */
internal class ReviewStartSource(
    /** Remembered as the last source started, so it must stay the same between releases. */
    val id: String,
    val title: String,
    val hint: String,
)

/**
 * The sources a review panel offers on the Start page. Picking one shows its [fields] and [preview]s its files; the review itself,
 * with the work running on it, stays on its source until [apply].
 */
internal interface ReviewStartSources {
    val options: List<ReviewStartSource>

    /** The option of the review's current source. */
    val applied: ReviewStartSource

    /** The option whose files the page lists: the previewed one, else [applied]. */
    val shown: ReviewStartSource

    /** The inputs of the [select]ed option, shown beneath it. */
    val fields: JComponent

    /** Optional details shown above the Start button while one of this source's options is selected. */
    val details: JComponent? get() = null

    /** Shows the inputs [source] needs in [fields]. */
    fun select(source: ReviewStartSource)

    /**
     * Lists the files of the selected option without touching the review, unless they already show. Returns why they cannot be
     * listed yet, or null.
     */
    fun preview(): String?

    /**
     * Makes the selected option and its inputs the review's source, unless they already are. Returns what the user must correct,
     * changing nothing, or null.
     */
    fun apply(): String?

    /** Reads the shown files again. */
    fun refresh()

    /** Keeps the inputs for the next session, once a review starts on them. */
    fun remember()
}

/** A listener that runs [action] after any edit of a document. */
internal fun onDocumentChange(action: () -> Unit): DocumentListener =
    object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) = action()
    }
