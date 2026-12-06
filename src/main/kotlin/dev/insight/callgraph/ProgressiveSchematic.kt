package dev.insight.callgraph

import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import dev.insight.enrichment.liftCalls
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphNode
import dev.insight.graph.CallGraphResult
import dev.insight.graph.RelationKind
import dev.insight.graph.hierarchy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Thrown when explored sources changed and the graph needs a refresh before continuing. */
internal class StaleSchematicException(
    message: String,
) : IllegalStateException(message)

/**
 * A smart read in which PSI matches every document, so the document stamps recorded with a graph describe the text the
 * graph was read from: an edit not yet committed would otherwise be stamped as read while the graph shows the old PSI.
 */
private suspend fun <T> sourceRead(
    project: Project,
    action: () -> T,
): T = constrainedReadAction(ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project), action = action)

/** One exploration, with stable symbol ids and only explicitly opened scopes resolved. */
internal class ProgressiveSchematic private constructor(
    private val project: Project,
    initial: CallGraphResult,
    private var stamps: Map<VirtualFile, FileStamp>,
) {
    @Volatile var result: CallGraphResult = initial
        private set
    private val mutex = Mutex()
    private val opened = hashSetOf<Int>()
    private val openedWhole = hashSetOf<Int>()

    suspend fun findUsages(
        id: Int,
        limit: Int = 100,
    ): SchematicUsageSearch =
        mutex.withLock {
            val found =
                sourceRead(project) {
                    checkSources()
                    findSchematicUsages(project, result, id, limit).let { it to fileStamps(it.result) }
                }
            result = found.first.result
            stamps = found.second
            found.first
        }

    private fun checkSources() {
        if (!stamps.all { (file, stamp) -> file.isValid && fileStamp(file) == stamp }) {
            throw StaleSchematicException("Source changed. Refresh the canvas to explore the updated code.")
        }
    }

    suspend fun ensureSourcesCurrent() =
        mutex.withLock {
            sourceRead(project) { checkSources() }
        }

    /** Resolves the scope [id]; [whole] also resolves the functions folded inside it, as a reader of all its lines needs. */
    suspend fun expand(
        id: Int,
        whole: Boolean = false,
    ) = mutex.withLock {
        if (id in openedWhole || !whole && id in opened) return@withLock
        val next =
            sourceRead(project) {
                checkSources()
                val element =
                    result.pointers
                        .getOrNull(id)
                        ?.element
                        ?.takeIf { it.isValid }
                        ?: throw StaleSchematicException("Source is no longer available. Refresh the canvas.")
                val branch = ProjectGraphAnalyzer.buildScope(project, element, foldFunctions = !whole)
                val merged =
                    mergeSchematicResults(result, branch) { snapshot, node ->
                        val target = snapshot.pointers.getOrNull(node.id)?.element
                        Triple(node.filePath, target?.textOffset, node.kind) to node.unresolved
                    }
                merged to fileStamps(merged)
            }
        result = next.first
        stamps = next.second
        opened += id
        if (whole) openedWhole += id
    }

    /** Adds a complete file while keeping existing symbol ids stable. */
    suspend fun fileSchematic(file: VirtualFile): Schematic? {
        val id = fileDeclarations(file) ?: return null
        return schematic(id, whole = true)
    }

    /** Resolves all bodies in [files] and merges them into the graph without renumbering existing symbol ids. */
    suspend fun addFiles(files: List<VirtualFile>) =
        mutex.withLock {
            if (files.isEmpty()) return@withLock
            val next =
                sourceRead(project) {
                    checkSources()
                    val manager = PsiManager.getInstance(project)
                    val psiFiles = files.filter { it.isValid && !it.fileType.isBinary }.mapNotNull(manager::findFile)
                    if (psiFiles.isEmpty()) return@sourceRead null
                    val branch = ProjectGraphAnalyzer.buildFileSet(project, psiFiles)
                    val merged =
                        mergeSchematicResults(result, branch) { snapshot, node ->
                            val target = snapshot.pointers.getOrNull(node.id)?.element
                            Triple(node.filePath, target?.textOffset, node.kind) to node.unresolved
                        }
                    merged to fileStamps(merged)
                } ?: return@withLock
            result = next.first
            stamps = next.second
            val paths = files.mapTo(hashSetOf()) { it.path }
            openedWhole +=
                result.graph.nodes
                    .filter { it.kind == dev.insight.graph.SymbolKind.FILE && it.filePath in paths }
                    .map { it.id }
        }

    /** Registers a file's declarations without resolving references in every function body. */
    suspend fun fileDeclarations(file: VirtualFile): Int? =
        mutex.withLock {
            // The read may restart, so the merged graph and its stamps are published together once it has succeeded.
            val (id, merged, mergedStamps) =
                sourceRead(project) {
                    checkSources()
                    val psi = PsiManager.getInstance(project).findFile(file) ?: return@sourceRead null

                    fun fileId(snapshot: CallGraphResult) =
                        snapshot.graph.nodes
                            .firstOrNull { node ->
                                node.kind == dev.insight.graph.SymbolKind.FILE && snapshot.pointers.getOrNull(node.id)?.element == psi
                            }?.id
                    fileId(result)?.let { return@sourceRead Triple(it, null, null) }
                    val branch = ProjectGraphAnalyzer.buildScope(project, psi, declarationsOnly = true)
                    val merged =
                        mergeSchematicResults(result, branch) { snapshot, node ->
                            val target = snapshot.pointers.getOrNull(node.id)?.element
                            Triple(node.filePath, target?.textOffset, node.kind) to node.unresolved
                        }
                    Triple(fileId(merged), merged, fileStamps(merged))
                } ?: return@withLock null
            if (merged != null && mergedStamps != null) {
                result = merged
                stamps = mergedStamps
            }
            id
        }

    @Volatile private var analysis: SchematicAnalysis? = null

    /**
     * Expands [id], then builds its schematic from the expanded graph as a schematic level does; null when its source
     * is gone. [whole] reads all of its lines, with [Schematic.mentions]. Throws [StaleSchematicException] when the
     * explored sources changed, even if [id] was expanded before. Call off the EDT.
     */
    suspend fun schematic(
        id: Int,
        whole: Boolean = false,
    ): Schematic? {
        expand(id, whole)
        return mutex.withLock {
            val snapshot = result
            val facts = analysis?.takeIf { it.result === snapshot } ?: SchematicAnalysis(snapshot).also { analysis = it }
            val hierarchy = facts.hierarchy
            val calls = facts.calls
            sourceRead(project) {
                // The saved graph is rendered against current PSI, which must still be the text it was built from.
                checkSources()
                SchematicBuilder.build(snapshot, hierarchy, calls, id, whole)
            }
        }
    }

    companion object {
        /** Attaches indexed outward exploration to an existing graph. Read action only. */
        fun fromResult(
            project: Project,
            result: CallGraphResult,
        ) = ProgressiveSchematic(project, result, fileStamps(result))

        fun empty(project: Project) =
            ProgressiveSchematic(
                project,
                CallGraphResult(CallGraph(emptyList(), emptySet(), false, projectGraph = true), emptyList()),
                emptyMap(),
            )

        /** Prepares one shared graph for files opened together. */
        suspend fun openFiles(
            project: Project,
            files: List<VirtualFile>,
        ): ProgressiveSchematic =
            withContext(Dispatchers.Default) {
                sourceRead(project) {
                    val manager = PsiManager.getInstance(project)
                    val psiFiles = files.filter { it.isValid && !it.fileType.isBinary }.mapNotNull(manager::findFile)
                    val result = ProjectGraphAnalyzer.buildFileSet(project, psiFiles)
                    val paths = files.mapTo(hashSetOf()) { it.path }
                    fromResult(project, result).apply {
                        openedWhole +=
                            result.graph.nodes
                                .filter { it.kind == dev.insight.graph.SymbolKind.FILE && it.filePath in paths }
                                .map { it.id }
                    }
                }
            }

        suspend fun open(
            project: Project,
            file: VirtualFile,
        ): ProgressiveSchematic? =
            withContext(Dispatchers.Default) {
                sourceRead(project) {
                    val psi = PsiManager.getInstance(project).findFile(file) ?: return@sourceRead null
                    val initial = ProjectGraphAnalyzer.buildScope(project, psi, declarationsOnly = true)
                    if (initial.graph.nodes.isEmpty()) return@sourceRead null
                    ProgressiveSchematic(project, initial, fileStamps(initial))
                }
            }

        // Boundary declarations have already contributed names and offsets, so their files count as read too.
        // Keyed by VirtualFile, not PsiFile, so no PSI tree is retained for the life of the tab.
        private fun fileStamps(result: CallGraphResult): Map<VirtualFile, FileStamp> =
            result.pointers
                .mapNotNull { it?.element?.containingFile?.virtualFile }
                .distinct()
                .associateWith(::fileStamp)

        /**
         * Only cached documents are consulted, so no document is loaded for files nobody has open. A document counts only
         * while it has unsaved edits: once saved, its text is the file's, and the VirtualFile stamp covers that change.
         * This keeps a document opened after the snapshot from reading as a change.
         */
        private fun fileStamp(file: VirtualFile): FileStamp {
            val documents = FileDocumentManager.getInstance()
            val unsaved = documents.getCachedDocument(file)?.takeIf { documents.isDocumentUnsaved(it) }
            return FileStamp(file.modificationStamp, unsaved?.modificationStamp)
        }
    }

    private data class FileStamp(
        val file: Long,
        val unsaved: Long?,
    )
}

/** The graph facts a schematic is built from, computed once per graph snapshot. */
internal class SchematicAnalysis(
    val result: CallGraphResult,
) {
    val calls by lazy { liftCalls(result.graph).edges.filter { it.kind == RelationKind.CALL }.groupBy { it.caller } }
    val hierarchy by lazy { result.graph.hierarchy() }
}

/** Appends discoveries without renumbering cards, breadcrumbs or chat references already on screen. */
internal fun <K> mergeSchematicResults(
    previous: CallGraphResult,
    branch: CallGraphResult,
    key: (CallGraphResult, CallGraphNode) -> K,
): CallGraphResult {
    val nodes = previous.graph.nodes.toMutableList()
    val pointers = previous.pointers.toMutableList()
    val ids = nodes.associate { key(previous, it) to it.id }.toMutableMap()
    val mapped =
        branch.graph.nodes.associate { node ->
            node.id to
                ids.getOrPut(key(branch, node)) {
                    nodes.size.also { id ->
                        nodes += node.copy(id = id)
                        pointers += branch.pointers.getOrNull(node.id)
                    }
                }
        }

    fun id(value: Int) = mapped.getValue(value)
    val edges = previous.graph.edges + branch.graph.edges.map { it.copy(caller = id(it.caller), callee = id(it.callee)) }
    val occurrences =
        previous.occurrences +
            branch.occurrences.map { call ->
                call.copy(
                    owner = id(call.owner),
                    scope = id(call.scope),
                    targets = call.targets.map(::id),
                    unresolvedTarget = call.unresolvedTarget?.let(::id),
                    receiverTargets = call.receiverTargets.map(::id),
                    bindings = call.bindings.map(::id),
                    heldBy = call.heldBy.map(::id),
                    choices = call.choices.map(::id),
                )
            }
    return CallGraphResult(
        CallGraph(nodes, edges.toSet(), false, projectGraph = true),
        pointers,
        occurrences.distinctBy { Triple(it.filePath, it.startOffset, it.operation) },
    )
}
