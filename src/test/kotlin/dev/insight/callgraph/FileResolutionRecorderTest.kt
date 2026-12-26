package dev.insight.callgraph

import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class FileResolutionRecorderTest {
    private val keys = listOf(key("A.kt", 0), key("lib/B.kt", 0), key("lib/B.kt", 5))

    private fun key(
        path: String,
        offset: Int,
    ): NodeKey = Triple(path, offset, SymbolKind.FUNCTION)

    private fun recorder(parents: Map<NodeKey, NodeKey> = emptyMap()) =
        FileResolutionRecorder(
            filePath = "A.kt",
            keyOf = keys::getOrNull,
            idOf = { keys.indexOf(it).takeIf { id -> id >= 0 } },
            boundaryParent = parents::get,
            node = { CallGraphNode(it, "n$it", "", "", 0, true) },
            pointer = {
                @Suppress("UNCHECKED_CAST")
                Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SmartPsiElementPointer::class.java)) { _, _, _ -> null }
                    as SmartPsiElementPointer<PsiElement>
            },
        )

    private fun FileResolutionRecorder.result() = result("A.kt", FileStamp(1, 2), emptyList())

    @Test fun `a boundary node follows its owners and is recorded once`() {
        val recorder = recorder(mapOf(keys[2] to keys[1]))
        recorder.boundaryReached(2, keys[2])
        recorder.boundaryReached(1, keys[1])
        recorder.boundaryReached(2, keys[2])

        val result = recorder.result()
        assertEquals(listOf(keys[1], keys[2]), result.boundaryNodes.map { it.key })
        assertEquals(listOf(CachedEdge(keys[1], keys[2], RelationKind.CONTAINS)), result.edges)
    }

    @Test fun `edges are cached by key, or by index for unresolved nodes`() {
        val recorder = recorder()
        recorder.unresolvedAdded(7)
        repeat(2) { recorder.edgeAdded(CallGraphEdge(0, 1, RelationKind.CALL)) }
        recorder.edgeAdded(CallGraphEdge(0, 7, RelationKind.CONTAINS))
        recorder.edgeAdded(CallGraphEdge(7, 0, RelationKind.CALL))
        recorder.edgeAdded(CallGraphEdge(0, 9, RelationKind.CALL))

        val result = recorder.result()
        assertEquals(listOf(CachedEdge(keys[0], keys[1], RelationKind.CALL)), result.edges)
        assertEquals(listOf(CachedUnresolvedEdge(keys[0], 0, RelationKind.CONTAINS)), result.unresolvedEdges)
    }

    @Test fun `references record other files, directories, names and unresolved targets`() {
        val recorder = recorder()
        recorder.fileReferenced("A.kt")
        recorder.fileReferenced("lib/B.kt")
        recorder.directoryReferenced(null, "pkg", RelationKind.CALL)
        recorder.referenceResolved("load", resolved = true)
        assertFalse(recorder.result().hasUnresolved)
        recorder.referenceResolved("missing", resolved = false)

        val result = recorder.result()
        assertEquals(setOf("lib/B.kt"), result.referencedFiles)
        assertEquals(setOf("pkg"), result.referencedDirectories)
        assertEquals(emptyList<CachedDirectoryEdge>(), result.directoryEdges)
        assertTrue(result.hasUnresolved)
        assertTrue(result.referencedNames.containsAll(listOf("load", "missing")))
    }
}
