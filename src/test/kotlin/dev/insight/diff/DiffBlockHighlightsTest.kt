package dev.insight.diff

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.model.ReviewFile

class DiffBlockHighlightsTest : BasePlatformTestCase() {
    private val file =
        ReviewFile(
            "src/A.java",
            "/src/A.java",
            null,
            "modified",
            "@@ -1 +1 @@\n-class A {}\n+class B {}\n",
            "1",
            "class A {}",
            "class B {}",
        )

    fun testABlockIsHighlightedOnceAndReusedByTheNextViewOfIt() {
        val highlights = DiffBlockHighlights(project)
        Disposer.register(testRootDisposable, highlights)
        val first = SummaryDiffBlockView(file, 1.0)
        highlights.attach(first)
        PlatformTestUtil.waitWithEventsDispatching("The block should be highlighted", { first.rowSpans != null }, 30)
        assertEquals(first.block.lines.size, first.rowSpans!!.size)

        val second = SummaryDiffBlockView(file, 2.0)
        highlights.attach(second)
        assertSame(first.rowSpans, second.rowSpans)
    }

    fun testADisposedHighlighterLeavesViewsPlain() {
        val highlights = DiffBlockHighlights(project)
        Disposer.dispose(highlights)
        val view = SummaryDiffBlockView(file, 1.0)
        highlights.attach(view)
        assertNull(view.rowSpans)
    }
}
