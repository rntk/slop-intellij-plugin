package dev.insight.review.ui

/** Files a document builds at a time; each is a diff or source pane, so far more would stall the UI thread. */
internal const val DOCUMENT_PAGE_FILES = 200

/** The pages that cover [requested] files and, when given, the file at [index], so a revealed file is built. */
internal fun documentPage(
    requested: Int,
    index: Int?,
): Int = maxOf(requested, DOCUMENT_PAGE_FILES, index?.let { (it / DOCUMENT_PAGE_FILES + 1) * DOCUMENT_PAGE_FILES } ?: 0)
