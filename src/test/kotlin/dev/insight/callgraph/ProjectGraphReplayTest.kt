package dev.insight.callgraph

import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.CallOperation
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class ProjectGraphReplayTest {
    private fun key(name: String): NodeKey = Triple("/p/$name.kt", 0, SymbolKind.FUNCTION)

    private fun resolution(
        edges: List<CachedEdge> = emptyList(),
        unresolvedEdges: List<CachedUnresolvedEdge> = emptyList(),
        directoryEdges: List<CachedDirectoryEdge> = emptyList(),
        boundaryNodes: List<CachedBoundaryNode> = emptyList(),
        unresolvedNodes: List<CachedUnresolvedNode> = emptyList(),
    ) = CachedFileResolution(
        "/p/a.kt",
        FileStamp(1, 1),
        emptyList(),
        emptySet(),
        emptySet(),
        emptySet(),
        false,
        boundaryNodes,
        unresolvedNodes,
        unresolvedEdges,
        edges,
        directoryEdges,
        emptyList(),
    )

    private val ids = mapOf(key("a") to 0, key("b") to 1)

    @Test fun `shadowed references are dropped but unrelated ones stay`() {
        val edges =
            listOf(
                CallGraphEdge(0, 1, RelationKind.REFERENCE),
                CallGraphEdge(0, 1, RelationKind.CALL),
                CallGraphEdge(1, 0, RelationKind.REFERENCE),
                CallGraphEdge(0, 2, RelationKind.CONTAINS),
            )
        assertEquals(
            listOf(
                CallGraphEdge(0, 1, RelationKind.CALL),
                CallGraphEdge(1, 0, RelationKind.REFERENCE),
                CallGraphEdge(0, 2, RelationKind.CONTAINS),
            ),
            withoutShadowedReferences(edges).toList(),
        )
        assertTrue(withoutShadowedReferences(emptyList()).isEmpty())
    }

    @Test fun `replay recreates edges whose ends are still in the graph`() {
        val cached =
            resolution(
                edges =
                    listOf(
                        CachedEdge(key("a"), key("b"), RelationKind.CALL),
                        CachedEdge(key("a"), key("gone"), RelationKind.CALL),
                        CachedEdge(key("gone"), key("b"), RelationKind.CALL),
                    ),
                unresolvedEdges =
                    listOf(
                        CachedUnresolvedEdge(key("a"), 1, RelationKind.CONTAINS),
                        CachedUnresolvedEdge(key("a"), 5, RelationKind.CONTAINS),
                        CachedUnresolvedEdge(key("gone"), 0, RelationKind.CONTAINS),
                    ),
                directoryEdges =
                    listOf(
                        CachedDirectoryEdge(key("b"), "/p/dir", RelationKind.IMPORT),
                        CachedDirectoryEdge(key("gone"), "/p/dir", RelationKind.IMPORT),
                    ),
            )
        val result = replayedEdges(cached, ids::get, listOf(10, 11)) { if (it == "/p/dir") listOf(20, 21) else emptyList() }
        assertEquals(
            listOf(
                CallGraphEdge(0, 1, RelationKind.CALL),
                CallGraphEdge(0, 11, RelationKind.CONTAINS),
                CallGraphEdge(1, 20, RelationKind.IMPORT),
                CallGraphEdge(1, 21, RelationKind.IMPORT),
            ),
            result,
        )
    }

    @Test fun `an unknown directory replays nothing`() {
        val cached = resolution(directoryEdges = listOf(CachedDirectoryEdge(key("a"), "/nowhere", RelationKind.IMPORT)))
        assertTrue(replayedEdges(cached, ids::get, emptyList()) { emptyList() }.isEmpty())
    }

    @Test fun `unresolved calls are held by non-file bindings only`() {
        val files = setOf(2)
        assertEquals(listOf(1, 3), heldBindings(emptyList(), listOf(1, 2, 3)) { it in files })
        assertTrue(heldBindings(listOf(7), listOf(1, 3)) { false }.isEmpty())
    }

    @Test fun `candidates without targets are explained`() {
        assertNotNull(unresolvedReason(emptyList(), 2))
        assertNull(unresolvedReason(emptyList(), 0))
        assertNull(unresolvedReason(listOf(1), 2))
    }

    @Test fun `only invocations are calls`() {
        assertEquals(RelationKind.CALL, relationOf(CallOperation.INVOKE))
        assertEquals(RelationKind.REFERENCE, relationOf(CallOperation.CALLABLE_REFERENCE))
    }

    private inline fun <reified T> fake(name: String): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
            when (method.name) {
                "toString" -> name
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                else -> throw UnsupportedOperationException(method.name)
            }
        } as T

    private fun node(name: String) = CallGraphNode(-1, name, "", "", 0, false)

    @Test fun `a stale pointer after a live one rejects the whole replay before anything is added`() {
        val live = fake<SmartPsiElementPointer<PsiElement>>("live")
        val stale = fake<SmartPsiElementPointer<PsiElement>>("stale")
        val element = fake<PsiElement>("element")
        val resolved = mutableListOf<String>()
        val resolve = { p: SmartPsiElementPointer<PsiElement> ->
            resolved += p.toString()
            element.takeIf { p === live }
        }
        val boundaryFirst =
            resolution(
                boundaryNodes = listOf(CachedBoundaryNode(key("x"), node("x"), live), CachedBoundaryNode(key("y"), node("y"), stale)),
            )
        assertNull(replayTargets(boundaryFirst, { false }, resolve))
        assertEquals(listOf("live", "stale"), resolved)

        val unresolvedLater =
            resolution(
                boundaryNodes = listOf(CachedBoundaryNode(key("x"), node("x"), live)),
                unresolvedNodes = listOf(CachedUnresolvedNode(node("u1"), live), CachedUnresolvedNode(node("u2"), stale)),
            )
        assertNull(replayTargets(unresolvedLater, { false }, resolve))
    }

    @Test fun `replay targets skip present and repeated keys but keep every unresolved node`() {
        val live = fake<SmartPsiElementPointer<PsiElement>>("live")
        val stale = fake<SmartPsiElementPointer<PsiElement>>("stale")
        val element = fake<PsiElement>("element")
        val x = CachedBoundaryNode(key("x"), node("x"), live)
        val cached =
            resolution(
                boundaryNodes =
                    listOf(
                        CachedBoundaryNode(key("a"), node("a"), stale),
                        x,
                        CachedBoundaryNode(key("x"), node("x again"), stale),
                    ),
                unresolvedNodes = listOf(CachedUnresolvedNode(node("u1"), live), CachedUnresolvedNode(node("u2"), live)),
            )
        val targets = replayTargets(cached, ids::containsKey) { p -> element.takeIf { p === live } }
        assertNotNull(targets)
        targets!!
        assertEquals(listOf(x to element), targets.boundary)
        assertEquals(listOf(element, element), targets.unresolved)
    }
}
