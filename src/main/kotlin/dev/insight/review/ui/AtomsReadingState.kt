package dev.insight.review.ui

/** Which tab is shown inside a file's summaries block in the Atoms document. */
internal enum class AtomFileTab { ATOMS, SUMMARY }

/** The Atoms page's reading state, kept across rebuilds of its card. */
internal class AtomsReadingState {
    /** Files the document builds, a page at a time. */
    var documentFiles = DOCUMENT_PAGE_FILES
    var showOnlyUnviewed = false

    /** Set as the filter turns off while the page animates, so the next page unfolds what the filter hid. */
    var revealViewed = false
    val viewed = AtomViewedState()

    /** The selected rail card's key. */
    var selected: String? = null

    /** The pinned sentence's part key, restored when the document is rebuilt with new summaries. */
    var pinned: String? = null

    /** The pinned file's path, restored when the document is rebuilt. */
    var pinnedFile: String? = null

    /** The source card's width the reader chose by dragging its edge, in screen pixels; null sizes it to its code. */
    var cardWidth: Int? = null

    /** Active tab on file and topic/group preview cards when summaries are available. */
    var previewTab: AtomPreviewTab = AtomPreviewTab.SOURCE

    private val fileTabs = HashMap<String, AtomFileTab>()

    fun fileTab(path: String): AtomFileTab = fileTabs[path] ?: AtomFileTab.ATOMS

    fun setFileTab(
        path: String,
        tab: AtomFileTab,
    ) {
        if (tab == AtomFileTab.ATOMS) fileTabs.remove(path) else fileTabs[path] = tab
    }

    /** Starts reading from the top, as when the page shows another scope. */
    fun resetForScope() {
        documentFiles = DOCUMENT_PAGE_FILES
        selected = null
        pinned = null
        pinnedFile = null
        fileTabs.clear()
        previewTab = AtomPreviewTab.SOURCE
    }
}
