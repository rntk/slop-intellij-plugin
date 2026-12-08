package dev.insight.callgraph

import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.CallOccurrence
import dev.insight.graph.CallOperation
import dev.insight.graph.ControlFrame
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind

/** Identifies a declaration across builds: its file path, text offset and kind, as [ProjectGraphAnalyzer.key] does. */
internal typealias NodeKey = Triple<String, Int, SymbolKind>

/** PSI and VFS modification stamps of a file when its declarations were read; any difference means it changed. */
internal data class FileStamp(
    val psiStamp: Long,
    val vfsStamp: Long,
)

/** What a declaration offers to references from other files; a change here can change how they resolve. */
internal data class DeclarationSignature(
    val kind: SymbolKind,
    val name: String,
    val container: String,
    val header: String?,
)

/** A declaration outside the analyzed files that a file's references reached, with a pointer to recreate it. */
internal class CachedBoundaryNode(
    val key: NodeKey,
    val node: CallGraphNode,
    val pointer: SmartPsiElementPointer<PsiElement>,
)

/** A location-specific node for a call without a target; it has no [NodeKey], so edges address it by index. */
internal class CachedUnresolvedNode(
    val node: CallGraphNode,
    val pointer: SmartPsiElementPointer<PsiElement>,
)

internal data class CachedEdge(
    val from: NodeKey,
    val to: NodeKey,
    val kind: RelationKind,
)

/** An edge to the [unresolvedIndex]th [CachedFileResolution.unresolvedNodes] entry. */
internal data class CachedUnresolvedEdge(
    val from: NodeKey,
    val unresolvedIndex: Int,
    val kind: RelationKind,
)

/** A package import that resolved to a directory; replay links the graph files currently directly inside it. */
internal data class CachedDirectoryEdge(
    val from: NodeKey,
    val directoryPath: String,
    val kind: RelationKind,
)

/** A [CallOccurrence] with graph ids replaced by [NodeKey]s, so it can be replayed into a builder with other ids. */
internal data class CachedOccurrence(
    val ownerKey: NodeKey,
    val scopeKey: NodeKey,
    val filePath: String,
    val startOffset: Int,
    val endOffset: Int,
    val expression: String,
    val text: String,
    val operation: CallOperation,
    val targetKeys: List<NodeKey>,
    val unresolvedIndex: Int?,
    val receiver: String?,
    val receiverTargetKeys: List<NodeKey>,
    val bindingKeys: List<NodeKey>,
    val frames: List<ControlFrame>,
    val receiverType: String?,
    val unresolvedReason: String?,
    val byName: Boolean,
    val heldByKeys: List<NodeKey>,
    val choiceKeys: List<NodeKey>,
) {
    /** The occurrence with the ids of [idOf] and [unresolvedIds]; null when its owner is no longer in the graph. */
    fun toOccurrence(
        idOf: (NodeKey) -> Int?,
        unresolvedIds: List<Int>,
    ): CallOccurrence? {
        val owner = idOf(ownerKey) ?: return null
        val scope = idOf(scopeKey) ?: owner

        fun ids(keys: List<NodeKey>) = keys.mapNotNull(idOf).distinct()
        return CallOccurrence(
            owner = owner,
            scope = scope,
            filePath = filePath,
            startOffset = startOffset,
            endOffset = endOffset,
            expression = expression,
            text = text,
            operation = operation,
            targets = ids(targetKeys),
            unresolvedTarget = unresolvedIndex?.let(unresolvedIds::getOrNull),
            receiver = receiver,
            receiverTargets = ids(receiverTargetKeys),
            bindings = ids(bindingKeys),
            frames = frames,
            receiverType = receiverType,
            unresolvedReason = unresolvedReason,
            byName = byName,
            heldBy = ids(heldByKeys),
            choices = ids(choiceKeys),
        )
    }
}

/**
 * Everything resolving [filePath] added to the graph, with what that resolution depended on: the files and directories
 * its references reached, the identifiers it named, and whether some reference did not resolve.
 */
internal class CachedFileResolution(
    val filePath: String,
    val fileStamp: FileStamp,
    val declarations: List<DeclarationSignature>,
    val referencedFiles: Set<String>,
    val referencedDirectories: Set<String>,
    val referencedNames: Set<String>,
    val hasUnresolved: Boolean,
    val boundaryNodes: List<CachedBoundaryNode>,
    val unresolvedNodes: List<CachedUnresolvedNode>,
    val unresolvedEdges: List<CachedUnresolvedEdge>,
    val edges: List<CachedEdge>,
    val directoryEdges: List<CachedDirectoryEdge>,
    val occurrences: List<CachedOccurrence>,
)

/** The per-file resolutions of one application graph build, valid for the language extensions and project roots it saw. */
internal class ProjectGraphSnapshot(
    val extensionStamp: Long,
    val projectRootStamp: Long,
    val files: Map<String, CachedFileResolution>,
)

/**
 * Decides which files of a [ProjectGraphSnapshot] can be replayed instead of resolved again. A file is reused only when
 * it is unchanged, no file its references reached changed, no directory it imported gained or lost a file, and no
 * declaration it could name by an identifier appeared, disappeared or changed its signature. A file with unresolved
 * references is resolved again whenever any declaration changed, since a new one may now be its target.
 */
internal class ProjectGraphInvalidation private constructor(
    private val reusable: Map<String, CachedFileResolution>,
) {
    fun reusable(path: String): CachedFileResolution? = reusable[path]

    val size: Int get() = reusable.size

    companion object {
        private val NONE = ProjectGraphInvalidation(emptyMap())

        fun compute(
            previous: ProjectGraphSnapshot?,
            extensionStamp: Long,
            projectRootStamp: Long,
            fileStamps: Map<String, FileStamp>,
            fileDeclarations: Map<String, List<DeclarationSignature>>,
        ): ProjectGraphInvalidation {
            if (previous == null || previous.extensionStamp != extensionStamp || previous.projectRootStamp != projectRootStamp) return NONE
            val changedFiles = hashSetOf<String>()
            val changedDirectories = hashSetOf<String>()
            val changedNames = hashSetOf<String>()

            fun changedSignatures(
                before: List<DeclarationSignature>,
                after: List<DeclarationSignature>,
            ) {
                val old = before.toSet()
                val new = after.toSet()
                for (signature in (old - new) + (new - old)) {
                    collectIdentifiers(signature.name, changedNames)
                    collectIdentifiers(signature.container, changedNames)
                }
            }
            for ((path, stamp) in fileStamps) {
                val cached = previous.files[path]
                if (cached == null) {
                    changedFiles += path
                    changedDirectories += parentPath(path)
                    changedSignatures(emptyList(), fileDeclarations[path].orEmpty())
                } else if (cached.fileStamp != stamp) {
                    changedFiles += path
                    changedSignatures(cached.declarations, fileDeclarations[path].orEmpty())
                }
            }
            for ((path, cached) in previous.files) {
                if (path in fileStamps) continue
                changedFiles += path
                changedDirectories += parentPath(path)
                changedSignatures(cached.declarations, emptyList())
            }
            val anyDeclarationChanged = changedNames.isNotEmpty()
            val reusable = HashMap<String, CachedFileResolution>()
            for ((path, cached) in previous.files) {
                if (path in changedFiles) continue
                if (cached.referencedFiles.any { it in changedFiles }) continue
                if (cached.referencedDirectories.any { it in changedDirectories }) continue
                if (anyDeclarationChanged && cached.hasUnresolved) continue
                if (cached.referencedNames.any { it in changedNames }) continue
                reusable[path] = cached
            }
            return ProjectGraphInvalidation(reusable)
        }

        private fun parentPath(path: String): String = path.substringBeforeLast('/', "")
    }
}

private val IDENTIFIER = Regex("[\\p{L}_$][\\p{L}\\p{N}_$]*")

/** Adds every identifier-like word of [text] to [into]; used to tell which declarations a file may name. */
internal fun collectIdentifiers(
    text: String,
    into: MutableSet<String>,
) {
    IDENTIFIER.findAll(text).forEach { into += it.value }
}

/** References are redundant where the same pair is also called: the call edge says more. */
internal fun withoutShadowedReferences(edges: Collection<CallGraphEdge>): Set<CallGraphEdge> {
    val calls = edges.filter { it.kind == RelationKind.CALL }.mapTo(hashSetOf()) { it.caller to it.callee }
    return edges.filterTo(linkedSetOf()) { it.kind != RelationKind.REFERENCE || (it.caller to it.callee) !in calls }
}

/**
 * The edges of [cached] that can be recreated now: [idOf] gives the current id of a key (null when it is gone),
 * [unresolvedIds] the ids of the replayed unresolved nodes and [filesIn] the graph files directly inside a directory.
 */
internal fun replayedEdges(
    cached: CachedFileResolution,
    idOf: (NodeKey) -> Int?,
    unresolvedIds: List<Int>,
    filesIn: (String) -> List<Int>,
): List<CallGraphEdge> {
    val result = mutableListOf<CallGraphEdge>()
    for (e in cached.edges) {
        val fromId = idOf(e.from) ?: continue
        val toId = idOf(e.to) ?: continue
        result += CallGraphEdge(fromId, toId, e.kind)
    }
    for (e in cached.unresolvedEdges) {
        val fromId = idOf(e.from) ?: continue
        val toId = unresolvedIds.getOrNull(e.unresolvedIndex) ?: continue
        result += CallGraphEdge(fromId, toId, e.kind)
    }
    for (e in cached.directoryEdges) {
        val fromId = idOf(e.from) ?: continue
        filesIn(e.directoryPath).forEach { result += CallGraphEdge(fromId, it, e.kind) }
    }
    return result
}

/** A call through a callable value (parameter, property, variable) continues at that binding; only when nothing was resolved. */
internal fun heldBindings(
    targets: List<Int>,
    bindings: List<Int>,
    isFile: (Int) -> Boolean,
): List<Int> = if (targets.isEmpty()) bindings.filter { !isFile(it) } else emptyList()

/** Why a call stays unresolved although the IDE returned [candidateCount] candidates; null when it resolved or had none. */
internal fun unresolvedReason(
    resolvedTargets: List<Int>,
    candidateCount: Int,
): String? =
    if (resolvedTargets.isEmpty() && candidateCount > 0) {
        "Implementation unknown: the IDE returned candidates without navigable source declarations."
    } else {
        null
    }

/** Invocations are calls; any other use of a symbol is a reference. */
internal fun relationOf(operation: CallOperation): RelationKind =
    if (operation == CallOperation.INVOKE) {
        RelationKind.CALL
    } else {
        RelationKind.REFERENCE
    }
