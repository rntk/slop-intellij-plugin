package dev.insight.review

import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import dev.insight.agent.findSourceFile
import dev.insight.callgraph.CallGraphLanguageSupport
import dev.insight.callgraph.ProjectGraphAnalyzer
import dev.insight.callgraph.callGraphCodeStamp
import dev.insight.core.withFractionProgress
import dev.insight.graph.RelationKind
import dev.insight.ui.childSupervisorScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Short source snippet around [highlightLine], with 1-based [firstLine] and common indentation stripped. */
internal data class CodeSnippet(
    val firstLine: Int,
    val highlightLine: Int,
    val lines: List<String>,
)

/** One resolved code connection occurrence between two files; see [TreeConnectionSite.withSnippets] for its snippets. */
internal data class TreeConnectionOccurrence(
    val kind: RelationKind,
    val fromLine: Int?,
    val toLine: Int?,
    val fromSnippet: CodeSnippet? = null,
    val toSnippet: CodeSnippet? = null,
)

/**
 * Link between two files in the review: [fromLine]/[toLine] hold the primary representative site for navigation,
 * while [occurrences] holds all resolved occurrences (capped) and [totalOccurrences] records the full count.
 */
internal data class TreeConnectionSite(
    val fromLine: Int?,
    val toLine: Int?,
    val occurrences: List<TreeConnectionOccurrence> = emptyList(),
    val totalOccurrences: Int = occurrences.size,
) {
    /**
     * Completed one-line brief of how the source uses the target, shown beside Tree rows and atop the link window.
     * Accessed on the EDT.
     */
    var brief: String? = null

    /** The version of the prompts [brief] and [occurrenceBriefs] were written with; see [useBriefs]. */
    var briefVersion = BriefVersion.DEFAULT
        private set

    /** Completed one-line briefs of single [occurrences] by index, shown beside their snippets. Accessed on the EDT. */
    val occurrenceBriefs: MutableMap<Int, String> = HashMap()

    /** Drops the briefs that were written with other prompts than those of [version], so that they are written again. */
    fun useBriefs(version: BriefVersion) {
        if (version.link != briefVersion.link) brief = null
        if (version.occurrence != briefVersion.occurrence) occurrenceBriefs.clear()
        briefVersion = version
    }

    /** Whether briefs written with [version] still belong here; edited prompts may have replaced them meanwhile. */
    fun keepsBriefs(version: BriefVersion): Boolean = version == briefVersion

    /** Reads snippets for the indexed source version; null when [occurrences] already hold theirs. */
    var snippets: (suspend (List<TreeConnectionOccurrence>) -> List<TreeConnectionOccurrence>)? = null

    /** Reads snippets on demand so the index does not retain source text for every link. */
    suspend fun withSnippets(entries: List<TreeConnectionOccurrence> = occurrences): List<TreeConnectionOccurrence> =
        if (entries.isEmpty()) entries else snippets?.invoke(entries) ?: entries
}

/** Holds only the file and its version at the point where occurrence lines were computed. */
private class SnippetSource(
    private val file: VirtualFile,
    private val documentStamp: Long,
) {
    fun document(): Document? {
        if (!file.isValid) return null
        val manager = FileDocumentManager.getInstance()
        val cached = manager.getCachedDocument(file)
        // A document loaded from disk starts with its file's modification stamp.
        val document = cached ?: file.takeIf { it.modificationStamp == documentStamp }?.let(manager::getDocument)
        return document?.takeIf { it.modificationStamp == documentStamp }
    }
}

private fun snippetReader(
    from: SnippetSource?,
    to: SnippetSource?,
): suspend (List<TreeConnectionOccurrence>) -> List<TreeConnectionOccurrence> =
    { occurrences ->
        withContext(Dispatchers.IO) {
            readAction {
                val fromDocument = from?.document()
                val toDocument = to?.document()
                occurrences.map { occurrence ->
                    ProgressManager.checkCanceled()
                    occurrence.copy(
                        fromSnippet = occurrence.fromLine?.let { line -> fromDocument?.let { extractCodeSnippet(it, line) } },
                        toSnippet = occurrence.toLine?.let { line -> toDocument?.let { extractCodeSnippet(it, line) } },
                    )
                }
            }
        }
    }

internal data class TreeFileConnections(
    val incoming: Map<String, TreeConnectionSite>,
    val outgoing: Map<String, TreeConnectionSite>,
)

/** Files included in Tree Focus mode: the focused [targets], plus direct [incoming] and [outgoing] neighbors. */
internal data class TreeFocusLinks(
    val targets: Set<String>,
    val incoming: Set<String>,
    val outgoing: Set<String>,
) {
    val visibleFiles: Set<String> get() = targets + incoming + outgoing
    val linkedFiles: Set<String> get() = incoming + outgoing
}

internal fun collectRelatedFiles(
    paths: Collection<String>,
    links: Map<String, TreeFileConnections>,
): TreeFocusLinks? {
    if (paths.none { it in links }) return null
    val targets = paths.toCollection(LinkedHashSet())
    val incoming = LinkedHashSet<String>()
    val outgoing = LinkedHashSet<String>()
    for (path in targets) {
        val fileLinks = links[path] ?: continue
        for (src in fileLinks.incoming.keys) if (src !in targets) incoming += src
        for (dst in fileLinks.outgoing.keys) if (dst !in targets) outgoing += dst
    }
    return TreeFocusLinks(targets, incoming, outgoing)
}

internal fun extractCodeSnippet(
    text: CharSequence,
    line: Int,
    contextLines: Int = 1,
    maxLineChars: Int = 100,
): CodeSnippet? {
    if (line < 1 || text.isEmpty()) return null
    val allLines = text.split('\n')
    val count = if (allLines.size > 1 && allLines.last().isEmpty()) allLines.size - 1 else allLines.size
    if (line > count) return null
    val start = (line - contextLines).coerceAtLeast(1)
    val end = (line + contextLines).coerceAtMost(count)
    return buildCodeSnippet(start, line, (start..end).map { allLines[it - 1] }, maxLineChars)
}

internal fun extractCodeSnippet(
    document: Document,
    line: Int,
    contextLines: Int = 1,
    maxLineChars: Int = 100,
): CodeSnippet? {
    val count = document.lineCount
    if (line < 1 || line > count) return null
    val start = (line - contextLines).coerceAtLeast(1)
    val end = (line + contextLines).coerceAtMost(count)
    val slice =
        (start..end).map { lineNum ->
            val lineStart = document.getLineStartOffset(lineNum - 1)
            val lineEnd = document.getLineEndOffset(lineNum - 1)
            document.charsSequence.subSequence(lineStart, lineEnd).toString()
        }
    return buildCodeSnippet(start, line, slice, maxLineChars)
}

private fun buildCodeSnippet(
    firstLine: Int,
    highlightLine: Int,
    rawLines: List<String>,
    maxLineChars: Int,
): CodeSnippet {
    val expanded = rawLines.map { it.trimEnd('\r').replace("\t", "    ") }
    val minIndent =
        expanded
            .filter { it.isNotBlank() }
            .minOfOrNull { line -> line.indexOfFirst { it != ' ' }.let { if (it < 0) line.length else it } }
            ?: 0
    val dedented =
        expanded.map { line ->
            val trimmed =
                when {
                    minIndent == 0 -> line
                    line.length >= minIndent -> line.substring(minIndent)
                    else -> line.trimStart()
                }
            if (maxLineChars > 1 && trimmed.length > maxLineChars) trimmed.take(maxLineChars - 1) + "…" else trimmed
        }
    return CodeSnippet(firstLine, highlightLine, dedented)
}

/** Direct file links in one review scope, resolved against the IDE's current source. */
internal class TreeFileConnectionIndex(
    private val project: Project,
    private val sources: Map<String, String?>,
    ownerScope: CoroutineScope,
) {
    private data class Stamp(
        val psi: Long,
        val roots: Long,
        val fileStructure: Long,
    )

    private data class Snapshot(
        val stamp: Stamp,
        val codeOnly: Boolean,
        val links: Map<String, TreeFileConnections>,
    )

    private data class RawOccurrence(
        val kind: RelationKind,
        val fromLine: Int?,
        val toLine: Int?,
        val target: PsiElement,
    )

    private data class ResolvedScope(
        val stamp: Stamp,
        val codeOnly: Boolean,
        val files: Map<String, VirtualFile>,
        val paths: Map<VirtualFile, String>,
        val packageMembers: Map<VirtualFile?, List<String>>,
    )

    private val scope = ownerScope.childSupervisorScope()
    private val requestLock = Any()
    private var loading: Deferred<Unit>? = null

    @Volatile
    private var snapshot: Snapshot? = null

    /** Selection jobs share one build and can stop waiting independently. */
    suspend fun links(): Map<String, TreeFileConnections> {
        while (true) {
            scope.coroutineContext.ensureActive()
            cachedSnapshot()?.let { return it.links }
            val request =
                synchronized(requestLock) {
                    loading?.takeUnless { it.isCompleted } ?: scope
                        .async(start = CoroutineStart.LAZY) {
                            snapshot = cachedSnapshot() ?: buildSnapshot()
                        }.also { loading = it }
                }
            request.start()
            // Check the cache stamp again in case PSI changed while the shared request was finishing.
            request.await()
        }
    }

    fun cancel() = scope.cancel()

    fun matchesSources(other: Map<String, String?>): Boolean = sources == other

    private suspend fun cachedSnapshot(): Snapshot? {
        val cached = snapshot ?: return null
        return readSources { cached.takeIf { it.stamp == stamp(it.codeOnly) } }
    }

    private suspend fun buildSnapshot(): Snapshot =
        withBackgroundProgress(project, "Building code connections") {
            withContext(Dispatchers.Default) {
                var result: Snapshot? = null
                while (result == null) {
                    this@withContext.ensureActive()
                    withFractionProgress("Resolving links between files…") { report ->
                        val resolved =
                            readSources {
                                val psiFiles = resolveFiles()
                                val supports = CallGraphLanguageSupport.EP_NAME.extensionList
                                val supportedPaths = psiFiles.filterValues { file -> supports.any { it.supportsFile(file) } }.keys
                                // Unsupported files can still contribute links through the platform's generic references.
                                val codeOnly = supportedPaths.size == sources.size
                                val stamp = stamp(codeOnly)
                                val files = psiFiles.mapValues { (_, file) -> file.virtualFile }
                                val paths = files.entries.associate { (path, file) -> file to path }
                                val packageMembers =
                                    files.entries
                                        .filter { (path, _) -> path in supportedPaths }
                                        .groupBy({ (_, file) -> file.parent }, { (path, _) -> path })
                                ResolvedScope(stamp, codeOnly, files, paths, packageMembers)
                            }
                        val incoming = mutableMapOf<String, MutableMap<String, TreeConnectionSite>>()
                        val outgoing = mutableMapOf<String, MutableMap<String, TreeConnectionSite>>()
                        val total = resolved.files.size
                        var stale = false
                        for ((done, entry) in resolved.files.entries.withIndex()) {
                            val (from, virtualFile) = entry
                            report("Resolving links between files ($done of $total)", if (total > 0) done.toDouble() / total else null)
                            val fileOutgoing =
                                readSources {
                                    if (stamp(resolved.codeOnly) != resolved.stamp) return@readSources null
                                    val file =
                                        virtualFile.takeIf { it.isValid }?.let(PsiManager.getInstance(project)::findFile)
                                            ?: return@readSources emptyMap()
                                    resolveFileLinks(from, file, resolved)
                                }
                            if (fileOutgoing == null) {
                                stale = true
                                break
                            }
                            if (fileOutgoing.isNotEmpty()) {
                                outgoing.getOrPut(from, ::linkedMapOf).putAll(fileOutgoing)
                                for ((to, site) in fileOutgoing) {
                                    incoming.getOrPut(to, ::linkedMapOf)[from] = site
                                }
                            }
                        }
                        if (!stale) {
                            val links =
                                resolved.files.keys.associateWith {
                                    TreeFileConnections(incoming[it].orEmpty(), outgoing[it].orEmpty())
                                }
                            result = Snapshot(resolved.stamp, resolved.codeOnly, links)
                        }
                    }
                }
                checkNotNull(result)
            }
        }

    private fun stamp(codeOnly: Boolean): Stamp =
        Stamp(
            psi = if (codeOnly) callGraphCodeStamp(project) else PsiModificationTracker.getInstance(project).modificationCount,
            roots = ProjectRootModificationTracker.getInstance(project).modificationCount,
            fileStructure = VirtualFileManager.getInstance().structureModificationCount,
        )

    private suspend fun <T> readSources(action: () -> T): T =
        constrainedReadAction(
            ReadConstraint.inSmartMode(project),
            ReadConstraint.withDocumentsCommitted(project),
        ) { action() }

    private fun resolveFiles(): Map<String, PsiFile> {
        val manager = PsiManager.getInstance(project)
        return sources
            .mapNotNull { (path, absolutePath) ->
                ProgressManager.checkCanceled()
                val file = findSourceFile(project, path, absolutePath)
                if (file == null || file.fileType.isBinary) null else manager.findFile(file)?.let { path to it }
            }.toMap()
    }

    private fun resolveFileLinks(
        from: String,
        file: PsiFile,
        resolved: ResolvedScope,
    ): Map<String, TreeConnectionSite> {
        ProgressManager.checkCanceled()
        val priorities = mutableMapOf<String, Int>()
        val primaries = mutableMapOf<String, Pair<Int?, Int?>>()
        val collected = mutableMapOf<String, MutableList<RawOccurrence>>()
        val snippetSources = mutableMapOf<VirtualFile, SnippetSource>()

        fun sourceLine(element: PsiElement): Int? {
            val provider = element.containingFile?.viewProvider ?: return null
            val document = provider.document ?: return null
            val offset = element.textOffset.takeIf { it in 0..document.textLength } ?: return null
            val virtual = provider.virtualFile
            snippetSources.getOrPut(virtual) { SnippetSource(virtual, document.modificationStamp) }
            return document.getLineNumber(offset) + 1
        }

        // Name-only matches (for example `x.render()` with `x` untyped) are guesses, not links between files.
        ProjectGraphAnalyzer.relationsWithSites(file, inferredOnly = true) { _, target, kind, site ->
            if (kind == RelationKind.CONTAINS) return@relationsWithSites
            // Keep the first call in traversal order, then a usage, then an import for the primary site.
            val priority =
                when (kind) {
                    RelationKind.CALL -> 2
                    RelationKind.IMPORT -> 0
                    else -> 1
                }

            fun connect(to: String) {
                if (from == to) return
                val fromLine = sourceLine(site)
                val toLine = if (target is PsiDirectory || target is PsiFile) null else sourceLine(target)
                if (priorities.getOrDefault(to, -1) < priority) {
                    priorities[to] = priority
                    primaries[to] = fromLine to toLine
                }
                collected.getOrPut(to, ::mutableListOf) += RawOccurrence(kind, fromLine, toLine, target)
            }
            if (target is PsiDirectory) {
                // A package import can resolve to a directory rather than a declaration.
                if (kind == RelationKind.IMPORT) resolved.packageMembers[target.virtualFile]?.forEach(::connect)
            } else {
                target.containingFile
                    ?.virtualFile
                    ?.let(resolved.paths::get)
                    ?.let(::connect)
            }
        }
        val result = LinkedHashMap<String, TreeConnectionSite>(collected.size)
        for ((to, rawList) in collected) {
            val finalized = finalizeOccurrences(rawList)
            val occurrences = finalized.take(MAX_OCCURRENCES).map { TreeConnectionOccurrence(it.kind, it.fromLine, it.toLine) }
            val (primaryFrom, primaryTo) = primaries.getValue(to)
            result[to] =
                TreeConnectionSite(primaryFrom, primaryTo, occurrences, finalized.size).apply {
                    snippets = snippetReader(snippetSources[file.virtualFile], snippetSources[resolved.files[to]])
                }
        }
        return result
    }

    private fun finalizeOccurrences(rawList: List<RawOccurrence>): List<RawOccurrence> {
        val byLocation = LinkedHashMap<Pair<Int?, Int?>, RawOccurrence>()
        for (occ in rawList) {
            val key = occ.fromLine to occ.toLine
            val existing = byLocation[key]
            if (existing == null || occurrencePriority(occ.kind) > occurrencePriority(existing.kind)) {
                byLocation[key] = occ
            }
        }
        val deduplicated = byLocation.values.toList()
        // Drop qualifier references (e.g. `Api` in `Api.run()`) when a more specific member occurrence sits on the same line.
        val byFromLine = deduplicated.groupBy { it.fromLine }
        val filtered =
            deduplicated.filter { occ ->
                if (occ.kind != RelationKind.REFERENCE || occ.fromLine == null) return@filter true
                val siblings = byFromLine[occ.fromLine].orEmpty()
                siblings.none { other ->
                    other !== occ &&
                        other.kind != RelationKind.IMPORT &&
                        PsiTreeUtil.isAncestor(occ.target, other.target, true)
                }
            }
        return filtered.sortedWith(
            compareBy<RawOccurrence>(
                { it.kind == RelationKind.IMPORT },
                { it.fromLine ?: Int.MAX_VALUE },
                { it.toLine ?: Int.MAX_VALUE },
                { -occurrencePriority(it.kind) },
            ),
        )
    }

    private fun occurrencePriority(kind: RelationKind): Int =
        when (kind) {
            RelationKind.CALL -> 3
            RelationKind.INHERITS -> 2
            RelationKind.REFERENCE -> 1
            RelationKind.IMPORT -> 0
            RelationKind.CONTAINS -> -1
        }

    private companion object {
        const val MAX_OCCURRENCES = 30
    }
}
