package dev.insight.callgraph

import dev.insight.entrypoints.EntryPointKind
import dev.insight.graph.CallGraphNode
import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ManualFlowEntryPointTest {
    private fun function(
        name: String = "run",
        container: String = "Svc",
        location: String = "Svc.kt:12",
        path: String? = "/proj/src/Svc.kt",
        inProject: Boolean = true,
        kind: SymbolKind = SymbolKind.FUNCTION,
    ) = CallGraphNode(0, name, container, location, 0, inProject, kind, path)

    @Test fun `a project function becomes an entry point with relative path and line`() {
        val entry = function().manualFlowEntryPoint("/proj")!!
        assertEquals("src/Svc.kt", entry.path)
        assertEquals(12, entry.line)
        assertEquals("run", entry.symbol)
        assertEquals("Svc.run", entry.title)
        assertEquals(EntryPointKind.OTHER, entry.kind)
        assertEquals(1.0, entry.confidence, 0.0)
    }

    @Test fun `title is just the name without a container`() {
        assertEquals("run", function(container = " ").manualFlowEntryPoint("/proj")!!.title)
    }

    @Test fun `windows separators are normalised`() {
        val entry = function(path = "C:\\proj\\src\\Svc.kt").manualFlowEntryPoint(listOf("C:\\proj"))!!
        assertEquals("src/Svc.kt", entry.path)
    }

    @Test fun `the first containing root wins and blank roots are skipped`() {
        val entry = function().manualFlowEntryPoint(listOf("", "/other", "/proj/src", "/proj"))!!
        assertEquals("Svc.kt", entry.path)
    }

    @Test fun `unsuitable nodes give null`() {
        assertNull(function(inProject = false).manualFlowEntryPoint("/proj"))
        assertNull(function(kind = SymbolKind.CLASS).manualFlowEntryPoint("/proj"))
        assertNull(function(path = null).manualFlowEntryPoint("/proj"))
        assertNull(function().manualFlowEntryPoint(null as String?))
        assertNull(function().manualFlowEntryPoint(emptyList<String>()))
        assertNull(function(location = "Svc.kt").manualFlowEntryPoint("/proj"))
        assertNull(function(location = "Svc.kt:0").manualFlowEntryPoint("/proj"))
        assertNull(function(path = "/elsewhere/Svc.kt").manualFlowEntryPoint("/proj"))
        assertNotNull(function().manualFlowEntryPoint("/proj/"))
    }
}
