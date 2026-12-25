package dev.insight.review.wall

import com.intellij.ui.awt.RelativePoint
import dev.insight.linkedtext.ContextualLinkedTextNavigator
import dev.insight.linkedtext.LinkedTextNavigator
import dev.insight.linkedtext.ReportLink
import dev.insight.linkedtext.openReportFile
import dev.insight.linkedtext.openReportFileAsync
import dev.insight.links.SymbolCandidate
import dev.insight.links.SymbolCandidateFile
import dev.insight.links.SymbolHints
import dev.insight.links.SymbolMention
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Follows the links in a wall's summaries and chats: ranks the files and declarations a link may mean, then scrolls to a card that
 * is there, adds one that is not, or opens the editor.
 */
internal class WallNavigation(
    private val host: WallNavigationHost,
) {
    private val linkHost: WallLinkHost? get() = host.linkHost

    /** Path of the card whose text link is currently adding a new card, so the new card lands beside it. */
    var pendingAnchorPath: String? = null

    /** Incremented on each scope change so in-flight async link loads from an earlier scope are dropped. */
    @Volatile
    private var scopeGeneration: Int = 0
    private val pendingLoads = ConcurrentHashMap.newKeySet<Job>()

    /** Clears pending link state and cancels in-flight async loads when the wall switches to a new scope. */
    fun reset() {
        scopeGeneration++
        pendingAnchorPath = null
        pendingLoads.toList().forEach { it.cancel() }
        pendingLoads.clear()
    }

    private fun trackPendingLoad(job: Job) {
        if (job.isCompleted) return
        pendingLoads += job
        job.invokeOnCompletion { pendingLoads.remove(job) }
    }

    /** Context-aware link navigator for summaries and chats on this wall. */
    fun textNavigator(
        sourcePath: String?,
        fromChat: Boolean = false,
    ): LinkedTextNavigator =
        object : ContextualLinkedTextNavigator {
            override fun defaultFile(): String? = sourcePath

            override fun extraFiles(): List<String> =
                (host.views.map { it.block.path } + linkHost?.scopePaths().orEmpty() + linkHost?.previousPaths()?.keys.orEmpty()).distinct()

            override fun contextFiles(): List<String> =
                wallContextFiles(sourcePath, host.views.map { it.block.path }, linkHost?.scopePaths().orEmpty())

            override fun preferredFile(candidates: List<String>): String? =
                wallPreferredFile(
                    candidates,
                    sourcePath,
                    host.views.map { it.block.path }.toSet(),
                    linkHost?.scopePaths().orEmpty().toSet(),
                )

            override fun rankFiles(candidates: List<String>): List<String> =
                wallRankFiles(
                    candidates,
                    sourcePath,
                    host.views.map { it.block.path }.toSet(),
                    linkHost?.scopePaths().orEmpty().toSet(),
                )

            override fun shown(
                candidates: List<SymbolCandidate>,
                hints: SymbolHints,
            ): SymbolCandidate? {
                val mapped =
                    candidates.map { candidate ->
                        val resolved =
                            linkHost?.wallPathFor(candidate.path, candidate.absolutePath) ?: normalizeWallPath(candidate.path)
                        candidate.copy(path = resolved) to candidate
                    }
                val explicit = if (hints.files.firstOrNull() == sourcePath) emptyList() else hints.files.filter { it != sourcePath }
                val picked = wallPreferredSymbol(mapped.map { it.first }, sourcePath, host.views.map { it.block }, explicit) ?: return null
                return mapped.firstOrNull { it.first === picked }?.second ?: picked
            }

            override fun linkTooltip(link: ReportLink): String {
                val wallPaths = host.views.map { it.block.path }.toSet()
                val scopePaths =
                    linkHost?.scopePaths().orEmpty().toSet()
                val preferred = if (link.isAmbiguous) preferredFile(link.candidates) else null
                return wallLinkTooltip(link, wallPaths, scopePaths, linkHost?.isDiffWall == true, preferred)
            }

            override fun captureContextPick(
                link: ReportLink,
                path: String,
                absolutePath: String?,
            ) = linkHost?.captureContextPick(link, path, absolutePath)

            override val groupsDeclarationsByFile: Boolean get() = true

            override fun openFile(
                path: String,
                absolutePath: String?,
                lines: IntRange?,
                column: Int?,
            ) {
                followLink(sourcePath, path, absolutePath, lines, column, fromChat)
            }

            override fun openDeclaration(
                declaration: SymbolCandidate,
                mention: SymbolMention,
            ) {
                followLink(
                    sourcePath,
                    declaration.path,
                    declaration.absolutePath,
                    declaration.line..declaration.line,
                    declaration.column,
                    fromChat,
                )
            }

            override fun openDeclarations(
                file: SymbolCandidateFile,
                mention: SymbolMention,
                at: RelativePoint?,
            ) {
                val best = file.best
                val multiple = file.candidates.size > 1
                followLink(
                    sourcePath,
                    best.path,
                    best.absolutePath,
                    best.line..best.line,
                    best.column,
                    fromChat,
                    fallbackToEditor = !multiple,
                ) { path ->
                    if (path == null) {
                        if (multiple) chooseDeclarationForEditor(mention.name, file.candidates, at)
                    } else if (multiple) {
                        host.showLinkSites(wallDeclarationSites(path, mention.name, file), at)
                    }
                }
            }
        }

    private fun chooseDeclarationForEditor(
        name: String,
        candidates: List<SymbolCandidate>,
        at: RelativePoint?,
    ) {
        val p = host.project ?: return
        val unique = candidates.distinctBy { it.identity }
        val openCandidate: (SymbolCandidate) -> Unit = { c ->
            host.textScope?.launch { openReportFileAsync(p, c.path, c.line..c.line, c.column, c.absolutePath) }
                ?: openReportFile(p, c.path, c.line..c.line, c.column, c.absolutePath)
        }
        if (unique.size <= 1) {
            unique.firstOrNull()?.let(openCandidate)
            return
        }
        host.chooseDeclaration(name, unique, at ?: host.popupAnchor(), openCandidate)
    }

    private fun findUnloadedScopePath(resolved: String): String? {
        if (resolved in host.allPaths) return resolved
        val normalizedTarget = normalizeWallPath(resolved)
        host.allPaths.firstOrNull { normalizeWallPath(it) == normalizedTarget }?.let { return it }
        val previous = linkHost?.previousPaths().orEmpty()
        val renamed =
            previous[resolved]
                ?: previous.entries.firstOrNull { normalizeWallPath(it.key) == normalizedTarget }?.value
                ?: return null
        val normalizedRenamed = normalizeWallPath(renamed)
        return host.allPaths.firstOrNull { it == renamed || normalizeWallPath(it) == normalizedRenamed }
    }

    /**
     * Follows a link to [rawPath] at 1-based [lines], scrolling an existing card or adding a missing card first. A project file outside
     * the scope is read off the EDT, so its card arrives later; [onDone] gets the card's path, or null when it opened elsewhere.
     */
    fun followLink(
        sourcePath: String?,
        rawPath: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int? = null,
        fromChat: Boolean = false,
        fallbackToEditor: Boolean = true,
        onDone: (String?) -> Unit = {},
    ) {
        val resolved = linkHost?.wallPathFor(rawPath, absolutePath) ?: normalizeWallPath(rawPath)
        when (val move = wallTextMove(resolved, lines, host.views.map { it.block }, linkHost?.previousPaths().orEmpty())) {
            is WallTextMove.Scroll -> {
                scrollToCard(move, sourcePath, lines, fromChat)
                onDone(move.path)
            }
            is WallTextMove.AddAndScroll ->
                addCard(resolved, sourcePath, rawPath, absolutePath, lines, column, fromChat, fallbackToEditor, onDone)
        }
    }

    /** Scrolls to the card already on the wall, loading a cut line first. */
    private fun scrollToCard(
        move: WallTextMove.Scroll,
        sourcePath: String?,
        lines: IntRange?,
        fromChat: Boolean,
    ) {
        var row = move.row
        val currentBlock = host.views.firstOrNull { it.block.path == move.path }?.block
        val hasNewMatch =
            currentBlock != null &&
                lines != null &&
                currentBlock.lines.any { it.new != null && it.new in lines }
        if (lines != null && !hasNewMatch && currentBlock != null && currentBlock.hiddenLines > 0) {
            if (linkHost?.ensureLineLoaded(move.path, lines.first) == true) {
                host.views.firstOrNull { it.block.path == move.path }?.let { updated ->
                    row = wallTargetRow(updated.block.lines, lines)
                }
            }
        }
        host.revealBlock(move.path, row, focusSurface = !fromChat && sourcePath != null)
    }

    /** Adds the missing card and reveals it: from the scope at once, else from the project off the EDT, else opens the editor. */
    private fun addCard(
        resolved: String,
        sourcePath: String?,
        rawPath: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int?,
        fromChat: Boolean,
        fallbackToEditor: Boolean,
        onDone: (String?) -> Unit,
    ) {
        val addedPath =
            anchoredAt(sourcePath) {
                val inScopePath = findUnloadedScopePath(resolved)
                // ensureCard may put the card on the wall itself, so the layout freezes first and thaws if none came.
                val unfreeze = host.arrangeBeforeJoin()
                val targetPath = linkHost?.ensureCard(resolved, absolutePath, lines) ?: inScopePath
                if (targetPath != null) host.ensurePathLoaded(targetPath) else unfreeze()
                targetPath
            }
        if (addedPath != null) {
            onDone(revealAddedCard(addedPath, sourcePath, lines, fromChat))
            return
        }
        val links = linkHost
        val scope = host.textScope
        val p = host.project
        if (links != null && scope != null && p != null) {
            val expectedGeneration = scopeGeneration
            val job =
                scope.launch {
                    val source = links.loadProjectSource(resolved, absolutePath, lines)
                    if (scopeGeneration != expectedGeneration) return@launch
                    val path =
                        source?.let {
                            val unfreeze = host.arrangeBeforeJoin()
                            links.addProjectSource(it).also { added -> if (added == null) unfreeze() }
                        }
                    if (scopeGeneration != expectedGeneration) return@launch
                    if (path == null) {
                        if (fallbackToEditor && !p.isDisposed) openReportFileAsync(p, rawPath, lines, column, absolutePath)
                        onDone(null)
                        return@launch
                    }
                    anchoredAt(sourcePath) { host.ensurePathLoaded(path) }
                    onDone(revealAddedCard(path, sourcePath, lines, fromChat))
                }
            trackPendingLoad(job)
        } else {
            openInEditor(rawPath, absolutePath, lines, column, fallbackToEditor, onDone)
        }
    }

    /** Opens a link no card can be added for, when [fallbackToEditor], then reports that it went elsewhere. */
    private fun openInEditor(
        rawPath: String,
        absolutePath: String?,
        lines: IntRange?,
        column: Int?,
        fallbackToEditor: Boolean,
        onDone: (String?) -> Unit,
    ) {
        val p = host.project
        if (fallbackToEditor && p != null) {
            val scope = host.textScope
            if (scope != null) {
                val expectedGeneration = scopeGeneration
                val job =
                    scope.launch {
                        if (scopeGeneration != expectedGeneration) return@launch
                        if (!p.isDisposed) openReportFileAsync(p, rawPath, lines, column, absolutePath)
                        onDone(null)
                    }
                trackPendingLoad(job)
                return
            }
            openReportFile(p, rawPath, lines, column, absolutePath)
        }
        onDone(null)
    }

    /** Runs [action] with the card it adds placed beside the card at [sourcePath]. */
    private inline fun <T> anchoredAt(
        sourcePath: String?,
        action: () -> T,
    ): T {
        pendingAnchorPath = sourcePath
        try {
            return action()
        } finally {
            pendingAnchorPath = null
        }
    }

    /** Reveals the freshly added card [path]; returns [path], or null when it isn't shown. */
    private fun revealAddedCard(
        path: String,
        sourcePath: String?,
        lines: IntRange?,
        fromChat: Boolean,
    ): String? {
        val view = host.views.firstOrNull { it.block.path == path } ?: return null
        host.revealBlock(path, wallTargetRow(view.block.lines, lines), focusSurface = !fromChat && sourcePath != null)
        return path
    }
}
