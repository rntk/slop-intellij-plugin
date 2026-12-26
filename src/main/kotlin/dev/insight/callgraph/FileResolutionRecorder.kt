package dev.insight.callgraph

import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.CallOccurrence
import dev.insight.graph.RelationKind

/**
 * Collects what resolving one file added to the graph, in terms of [NodeKey]s, so it can be cached and replayed. The graph
 * is read through [keyOf], [idOf], [boundaryParent], [node] and [pointer]; it reports its changes to the other methods.
 */
internal class FileResolutionRecorder(
    private val filePath: String?,
    private val keyOf: (Int) -> NodeKey?,
    private val idOf: (NodeKey) -> Int?,
    private val boundaryParent: (NodeKey) -> NodeKey?,
    private val node: (Int) -> CallGraphNode,
    private val pointer: (Int) -> SmartPsiElementPointer<PsiElement>,
) {
    private val referencedFiles = hashSetOf<String>()
    private val referencedDirectories = hashSetOf<String>()
    private val referencedNames = hashSetOf<String>()
    private var hasUnresolved = false
    private val boundaryNodes = mutableListOf<CachedBoundaryNode>()
    private val seenBoundaryKeys = hashSetOf<NodeKey>()
    private val unresolvedNodes = mutableListOf<CachedUnresolvedNode>()
    private val unresolvedIndexOf = hashMapOf<Int, Int>()
    private val edges = mutableListOf<CachedEdge>()
    private val unresolvedEdges = mutableListOf<CachedUnresolvedEdge>()
    private val directoryEdges = mutableListOf<CachedDirectoryEdge>()
    private val occurrences = mutableListOf<CachedOccurrence>()

    fun fileReferenced(path: String) {
        if (path != filePath) referencedFiles += path
    }

    /** A boundary node the file reached, preceded by its owners so that replay creates them first. */
    fun boundaryReached(
        id: Int,
        key: NodeKey,
    ) {
        if (!seenBoundaryKeys.add(key)) return
        val parentKey = boundaryParent(key)
        if (parentKey != null) {
            idOf(parentKey)?.let { parentId -> boundaryReached(parentId, parentKey) }
            edges += CachedEdge(parentKey, key, RelationKind.CONTAINS)
        }
        boundaryNodes += CachedBoundaryNode(key, node(id), pointer(id))
    }

    /** Call before the first edge to the unresolved node [id], which has no key. */
    fun unresolvedAdded(id: Int) {
        unresolvedIndexOf[id] = unresolvedNodes.size
        unresolvedNodes += CachedUnresolvedNode(node(id), pointer(id))
    }

    fun edgeAdded(edge: CallGraphEdge) {
        val fromKey = keyOf(edge.caller) ?: return
        val unresolvedIndex = unresolvedIndexOf[edge.callee]
        if (unresolvedIndex != null) {
            unresolvedEdges += CachedUnresolvedEdge(fromKey, unresolvedIndex, edge.kind)
        } else {
            val toKey = keyOf(edge.callee)
            if (toKey != null) edges += CachedEdge(fromKey, toKey, edge.kind)
        }
    }

    fun directoryReferenced(
        fromId: Int?,
        directoryPath: String,
        relation: RelationKind,
    ) {
        referencedDirectories += directoryPath
        fromId?.let(keyOf)?.let { fromKey -> directoryEdges += CachedDirectoryEdge(fromKey, directoryPath, relation) }
    }

    fun referenceResolved(
        expression: String,
        resolved: Boolean,
    ) {
        collectIdentifiers(expression, referencedNames)
        if (!resolved) hasUnresolved = true
    }

    fun occurrenceAdded(record: CallOccurrence) {
        collectIdentifiers(record.expression, referencedNames)
        record.receiver?.let { collectIdentifiers(it, referencedNames) }
        if (record.targets.isEmpty()) hasUnresolved = true

        fun keys(ids: List<Int>) = ids.mapNotNull(keyOf)
        occurrences +=
            CachedOccurrence(
                ownerKey = keyOf(record.owner)!!,
                scopeKey = keyOf(record.scope)!!,
                filePath = record.filePath,
                startOffset = record.startOffset,
                endOffset = record.endOffset,
                expression = record.expression,
                operation = record.operation,
                targetKeys = keys(record.targets),
                unresolvedIndex = record.unresolvedTarget?.let { unresolvedIndexOf[it] },
                receiver = record.receiver,
                receiverTargetKeys = keys(record.receiverTargets),
                bindingKeys = keys(record.bindings),
                frames = record.frames,
                receiverType = record.receiverType,
                unresolvedReason = record.unresolvedReason,
                byName = record.byName,
                heldByKeys = keys(record.heldBy),
                choiceKeys = keys(record.choices),
            )
    }

    fun result(
        path: String,
        stamp: FileStamp,
        declarations: List<DeclarationSignature>,
    ) = CachedFileResolution(
        filePath = path,
        fileStamp = stamp,
        declarations = declarations,
        referencedFiles = referencedFiles,
        referencedDirectories = referencedDirectories,
        referencedNames = referencedNames,
        hasUnresolved = hasUnresolved,
        boundaryNodes = boundaryNodes,
        unresolvedNodes = unresolvedNodes,
        unresolvedEdges = unresolvedEdges,
        edges = edges.distinct(),
        directoryEdges = directoryEdges.distinct(),
        occurrences = occurrences,
    )
}
