package dev.insight.chat

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.linkedtext.LinkedTextPane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.awt.Dimension
import java.awt.Point
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea

@Suppress("ktlint:standard:function-naming")
class ViewportBodiesTest : BasePlatformTestCase() {
    private val transcript = ChatTranscriptPanel(0)
    private val scroll = JScrollPane(transcript).apply { setSize(300, 200) }
    private val rows = mutableListOf<DeferredBody>()

    private fun bodies(
        followEnd: Boolean,
        builtHeight: Int = 50,
    ): ViewportBodies {
        repeat(200) { index ->
            rows += DeferredBody("row $index") { JPanel().apply { preferredSize = Dimension(100, builtHeight) } }
            transcript.add(rows.last())
        }
        return ViewportBodies(scroll, transcript, followEnd) { it as? DeferredBody }
    }

    private fun live() = rows.indices.filter { rows[it].content != null }

    private fun withPeer(block: () -> Unit) {
        scroll.addNotify()
        try {
            block()
        } finally {
            scroll.removeNotify()
        }
    }

    fun `test only rows near the viewport are built and far ones are released`() =
        withPeer {
            val bodies = bodies(followEnd = false)
            bodies.update()
            assertTrue(0 in live())
            assertTrue("${live().size} rows built", live().size < 40)

            scroll.viewport.viewPosition = Point(0, transcript.height / 2)
            bodies.update()
            assertFalse(0 in live())
            assertTrue("${live().size} rows built", live().size in 1..60)
            assertEquals("a released row keeps its height", 50, rows[0].height)
        }

    fun `test the first visible row stays in place while rows above it grow`() =
        withPeer {
            val bodies = bodies(followEnd = false, builtHeight = 90)
            bodies.update()
            scroll.viewport.viewPosition = Point(0, rows[100].y + 5)
            bodies.update()
            assertTrue(99 in live())
            assertEquals(5, scroll.viewport.viewPosition.y - rows[100].y)
        }

    fun `test following the end shows the last row`() =
        withPeer {
            bodies(followEnd = true, builtHeight = 90).update(toEnd = true)
            assertTrue(rows.lastIndex in live())
            assertFalse(0 in live())
            assertEquals(transcript.height, scroll.viewport.viewPosition.y + scroll.viewport.height)
        }

    fun `test a small upward scroll leaves the end`() =
        withPeer {
            bodies(followEnd = true).update(toEnd = true)
            val bar = scroll.verticalScrollBar
            val target = bar.value - bar.getUnitIncrement(-1)
            bar.value = target
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(target, bar.value)
        }

    fun `test without a laid-out viewport only a few rows are built`() {
        bodies(followEnd = true).update()
        assertEquals((200 - ViewportBodies.ROWS_WITHOUT_LAYOUT until 200).toList(), live())
    }

    fun `test a body with selected text is not released`() =
        withPeer {
            val area = JTextArea("selected")
            rows += DeferredBody("selected") { area }
            transcript.add(rows[0])
            val bodies = bodies(followEnd = false)
            bodies.update()
            area.select(0, 4)
            scroll.viewport.viewPosition = Point(0, transcript.height / 2)
            bodies.update()
            assertSame(area, rows[0].content)
            area.select(0, 0)
            bodies.update()
            assertNull(rows[0].content)
        }

    fun `test pending markdown keeps its height through materialization and release`() =
        withPeer {
            val scope = CoroutineScope(Job().apply { cancel() })
            repeat(40) {
                val markdown = "unique row $it\n" + "markdown body\n".repeat(8)
                val body = DeferredBody(markdown) { LinkedTextPane(project, scope).apply { this.markdown = markdown } }
                rows += body
                transcript.add(body)
            }
            scroll.validate()
            val reservedHeight = rows.first().height
            assertTrue(reservedHeight > 0)

            val bodies = ViewportBodies(scroll, transcript, false) { it as? DeferredBody }
            bodies.update()
            assertNotNull(rows.first().content)
            assertEquals(reservedHeight, rows.first().height)
            assertTrue("Materialization should stay near the viewport", live().size < 8)

            scroll.viewport.viewPosition = Point(0, rows[20].y)
            bodies.update()
            assertNull(rows.first().content)
            assertEquals(reservedHeight, rows.first().height)
        }

    fun `test estimated height wraps long lines`() {
        assertEquals(10, estimatedTextHeight("", 100, 10, 10))
        assertEquals(40, estimatedTextHeight("a".repeat(25) + "\nb", 100, 10, 10))
    }
}
