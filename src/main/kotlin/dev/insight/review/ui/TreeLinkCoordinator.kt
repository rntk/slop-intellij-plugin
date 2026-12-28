package dev.insight.review.ui

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import dev.insight.review.BriefVersion
import dev.insight.review.SharedCalls
import dev.insight.review.TreeBrief
import dev.insight.review.TreeBriefs
import dev.insight.review.TreeConnectionSite
import dev.insight.review.TreeFileConnections
import dev.insight.review.briefTreeLinks
import dev.insight.review.collectRelatedFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val LOG = logger<TreeLinkCoordinator>()

/** Every review file's resolved links; the PSI resolution behind it lives in the connection index. */
internal typealias TreeLinks = suspend () -> Map<String, TreeFileConnections>

/** Writes one-line link and occurrence briefs for review paths; one writer serves a single Summarize action. */
internal interface TreeLinkWriter {
    /** The prompts it writes with; stored briefs of another version are written again. */
    val version: BriefVersion get() = BriefVersion.DEFAULT

    suspend fun link(
        from: String,
        to: String,
        site: TreeConnectionSite,
    ): String

    suspend fun occurrence(
        from: String,
        to: String,
        site: TreeConnectionSite,
        index: Int,
    ): String
}

/** Where the coordinator shows its state: the current Tree board, if any. */
internal interface TreeLinkDisplay {
    fun showConnections(selection: TreeConnectionSelection?)

    fun showFocus(selection: TreeFocusSelection?)

    fun showBriefs(briefs: TreeBriefs?)

    /** Whether the board draws a row for [path]; links to files without one have no arrow to label. */
    fun drawn(path: String): Boolean

    fun hideConnectionPreview()
}

/**
 * Coordinates the Tree's link work, kept out of Swing: showing one file's links, focusing on a file's or folder's
 * linked files, and writing one-line briefs for a file and its links. Toggling the same file again hides its state and
 * cancels the work still running; a link brief written for the Tree or a link window is stored on its site and shown
 * in both, and the two asking for one at once share a single request. Runs on a single thread, such as the EDT.
 */
internal class TreeLinkCoordinator(
    private val scope: CoroutineScope,
    private val display: TreeLinkDisplay,
    /** Creates the writer behind briefs; null offers no briefs. */
    private val newWriter: (() -> TreeLinkWriter)? = null,
    /** One line about what a file does, or null when no summary is available. */
    private val fileBrief: suspend (String) -> String? = { null },
    /** Runs a Summarize action, reporting its briefs as they change; the default reports nothing beyond the display. */
    private val progress: suspend (title: String, run: suspend (report: (TreeBriefs) -> Unit) -> Unit) -> Unit = { _, run -> run {} },
) {
    var connectionSelection: TreeConnectionSelection? = null
        private set
    var focusSelection: TreeFocusSelection? = null
        private set
    var briefs: TreeBriefs? = null
        private set

    val canBrief: Boolean get() = newWriter != null

    private var connectionJob: Job? = null
    private var focusJob: Job? = null
    private var briefJob: Job? = null

    /** Calls in progress by the version of their prompts, so that an action with edited prompts does not join an older call. */
    private val linkBriefCalls = HashMap<BriefVersion, SharedCalls<TreeConnectionSite, String>>()

    /** Shows the links of [path], or hides them when they are shown. */
    fun toggleConnections(
        links: TreeLinks,
        path: String,
    ) {
        connectionJob?.cancel()
        if (connectionSelection?.path == path) {
            showConnections(null)
            return
        }
        showConnections(TreeConnectionSelection(path, message = RESOLVING))
        connectionJob =
            scope.launch {
                val selection =
                    try {
                        resolveConnections(links, path)
                    } catch (e: CancellationException) {
                        // Cancelled from the progress UI rather than by toggling or closing the chart: clear the pending message.
                        if (isActive) showConnections(null)
                        throw e
                    }
                if (isActive) showConnections(selection)
            }
    }

    /** The links of [path], or a selection whose message says why there are none. */
    private suspend fun resolveConnections(
        links: TreeLinks,
        path: String,
    ): TreeConnectionSelection =
        try {
            val connections = links()[path]
            if (connections == null) {
                TreeConnectionSelection(path, message = NO_SOURCE)
            } else {
                TreeConnectionSelection(path, connections)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            LOG.warn("Could not resolve code connections for $path", e)
            TreeConnectionSelection(path, message = "Could not resolve code connections. See the IDE log.")
        }

    private fun showConnections(selection: TreeConnectionSelection?) {
        connectionSelection = selection
        display.showConnections(selection)
        // Briefs describe the shown links; hiding them or showing another file's links drops the briefs.
        if (briefs != null && briefs?.path != selection?.path) {
            briefJob?.cancel()
            showBriefs(null)
        }
    }

    /**
     * Shows [path]'s links, then writes one-line briefs beside the rows: what [path] does and how each drawn linked file
     * relates to it. Toggling the same file again hides the briefs and cancels those still running.
     */
    fun toggleBriefs(
        links: TreeLinks,
        path: String,
    ) {
        val create = newWriter ?: return
        briefJob?.cancel()
        if (briefs?.takeIf { it.requested }?.path == path) {
            showBriefs(null)
            if (connectionSelection?.connections == null) showConnections(null)
            return
        }
        connectionJob?.cancel()
        if (connectionSelection?.path != path) showConnections(TreeConnectionSelection(path, message = RESOLVING))
        showBriefs(TreeBriefs.pending(path))
        briefJob =
            scope.launch {
                try {
                    val selection = resolveConnections(links, path)
                    if (!isActive) return@launch
                    showConnections(selection)
                    val connections =
                        selection.connections ?: run {
                            // The connection status already says why there are no links.
                            showBriefs(null)
                            return@launch
                        }
                    val writer by lazy(create)
                    progress("Summarizing ${path.substringAfterLast('/')} and its links") { report ->
                        briefTreeLinks(
                            path,
                            connections,
                            linked = display::drawn,
                            briefFile = fileBrief,
                            briefLink = { from, to, site -> linkBrief({ writer }, from, to, site) },
                            onUpdate = {
                                if (isActive) {
                                    showBriefs(it)
                                    report(it)
                                }
                            },
                        )
                    }
                } catch (e: CancellationException) {
                    // Cancelled from the progress UI: keep finished briefs and drop the pending ones.
                    if (isActive) {
                        if (connectionSelection?.connections == null) {
                            showConnections(null)
                        } else {
                            briefs?.let { showBriefs(it.withoutPending()) }
                        }
                    }
                    throw e
                }
            }
    }

    /** How [from] uses [to] in one line, written once per link and stored on [site]; callers at once share one request. */
    private suspend fun linkBrief(
        writer: () -> TreeLinkWriter,
        from: String,
        to: String,
        site: TreeConnectionSite,
    ): String {
        val version = writer().version
        site.useBriefs(version)
        return site.brief ?: linkBriefCalls.getOrPut(version) { SharedCalls(scope) }.await(site) {
            site.brief ?: writer().link(from, to, site).also { if (site.keepsBriefs(version)) site.brief = it }
        }
    }

    /**
     * The link window's briefs: the Tree's link brief, reused or written the same way, and one per occurrence. Each
     * Summarize action creates its own writer, so changed model settings apply to the next action.
     */
    fun connectionBriefing(currentVersion: () -> BriefVersion = { BriefVersion.DEFAULT }): TreeConnectionBriefing? {
        val create = newWriter ?: return null
        return TreeConnectionBriefing(currentVersion) {
            val writer by lazy(create)
            TreeConnectionBriefing.Request(
                prepare = { site -> site.useBriefs(writer.version) },
                link = { from, to, site ->
                    val known = site.brief
                    linkBrief({ writer }, from, to, site).also {
                        if (known == null && site.keepsBriefs(writer.version) && writer.version.link == currentVersion().link) {
                            linkBriefWritten(from, to, it)
                        }
                    }
                },
                occurrence = { from, to, site, index ->
                    site.occurrenceBriefs[index] ?: writer.occurrence(from, to, site, index).also {
                        if (site.keepsBriefs(writer.version)) site.occurrenceBriefs[index] = it
                    }
                },
            )
        }
    }

    /**
     * Shows a link brief the link window wrote beside its Tree row too: within the Tree's briefs when it shows that
     * link's, or on its own while the Tree shows the connections of either end.
     */
    private fun linkBriefWritten(
        from: String,
        to: String,
        text: String,
    ) {
        val connections = connectionSelection?.takeIf { it.path == from || it.path == to }?.connections
        val current =
            briefs?.takeIf { it.requested || it.path == connectionSelection?.path }
                ?: connectionSelection?.takeIf { connections != null }?.let { TreeBriefs(it.path, file = null) }
                ?: return

        val ready = TreeBrief.Ready(text)

        fun needsUpdate(
            briefs: Map<String, TreeBrief>,
            links: Map<String, TreeConnectionSite>?,
            other: String,
        ) = briefs[other] != ready && (other in briefs || !current.requested && links?.containsKey(other) == true)
        val next =
            when {
                current.path == to && needsUpdate(current.incoming, connections?.incoming, from) ->
                    current.copy(incoming = current.incoming + (from to ready))
                current.path == from && needsUpdate(current.outgoing, connections?.outgoing, to) ->
                    current.copy(outgoing = current.outgoing + (to to ready))
                else -> return
            }
        showBriefs(next)
    }

    private fun showBriefs(next: TreeBriefs?) {
        briefs = next
        display.showBriefs(next)
    }

    /** Focuses on the files linked to [files], those of the file or folder at [path], or leaves focus on the same path. */
    fun toggleFocus(
        links: TreeLinks,
        path: String,
        directory: Boolean,
        files: List<String>,
    ) {
        focusJob?.cancel()
        if (focusSelection?.path == path) {
            showFocus(null)
            return
        }
        showFocus(TreeFocusSelection(path, directory, message = "Resolving linked files…"))
        focusJob =
            scope.launch {
                val selection =
                    try {
                        val related = collectRelatedFiles(files, links())
                        if (related == null) {
                            TreeFocusSelection(path, directory, message = NO_SOURCE)
                        } else {
                            TreeFocusSelection(path, directory, related)
                        }
                    } catch (e: CancellationException) {
                        if (isActive) showFocus(null)
                        throw e
                    } catch (e: Exception) {
                        if (e is ControlFlowException) throw e
                        LOG.warn("Could not resolve linked files for $path", e)
                        TreeFocusSelection(path, directory, message = "Could not resolve linked files. See the IDE log.")
                    }
                if (isActive) showFocus(selection)
            }
    }

    fun clearFocus() {
        focusJob?.cancel()
        showFocus(null)
    }

    private fun showFocus(selection: TreeFocusSelection?) {
        focusSelection = selection
        display.showFocus(selection)
    }

    /** Cancels running work and forgets every selection, as when the review revision or its sources change. */
    fun reset() {
        connectionJob?.cancel()
        connectionJob = null
        briefJob?.cancel()
        briefJob = null
        briefs = null
        focusJob?.cancel()
        focusJob = null
        connectionSelection = null
        focusSelection = null
        display.hideConnectionPreview()
    }

    private companion object {
        const val RESOLVING = "Resolving code connections…"
        const val NO_SOURCE = "No live source available"
    }
}
