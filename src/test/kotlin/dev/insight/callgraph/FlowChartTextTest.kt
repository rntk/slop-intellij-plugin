package dev.insight.callgraph

import dev.insight.graph.SymbolKind
import org.junit.Assert.assertEquals
import org.junit.Test

class FlowChartTextTest {
    @Test fun `status reflects the graph and the chart`() {
        assertEquals("Building application graph…", chartStatus(false, Triple(1, 1, 1)))
        assertEquals("Add a function or flow to start a chart.", chartStatus(true, null))
        assertEquals("2 columns · 5 function steps · 1 subflows · static in-project calls", chartStatus(true, Triple(2, 5, 1)))
    }

    @Test fun `match count shows progress`() {
        assertEquals("", chartMatchCountText(true, 3, 1))
        assertEquals("No matches", chartMatchCountText(false, 0, -1))
        assertEquals("2 of 3", chartMatchCountText(false, 3, 1))
        assertEquals("3 matches", chartMatchCountText(false, 3, -1))
    }

    @Test fun `story position is one based`() {
        assertEquals("1/4", storyPositionText(0, 4))
    }

    @Test fun `step description skips empty parts`() {
        assertEquals("function run · F.kt:3 · does work", stepDescription(SymbolKind.FUNCTION, "run", "F.kt:3", "does work"))
        assertEquals("class A", stepDescription(SymbolKind.CLASS, "A", "", null))
    }

    @Test fun `region description falls back to function`() {
        assertEquals("Load · 3 call occurrences in Svc.run · right-click for source evidence", regionDescription("Load", 3, "Svc.run"))
        assertEquals("Load · 1 call occurrences in function · right-click for source evidence", regionDescription("Load", 1, null))
    }
}
