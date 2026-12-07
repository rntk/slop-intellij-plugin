package dev.insight.codereview

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.HeatScores
import java.awt.Component
import java.awt.Container
import java.awt.event.MouseEvent
import javax.swing.JLabel

@Suppress("ktlint:standard:function-naming")
class CodeHeatmapViewTest : BasePlatformTestCase() {
    private fun codeFile(
        path: String,
        text: String,
    ) = CodeFile(path, "/root/$path", text)

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < deadline) PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue(condition())
    }

    private fun click(
        canvas: CodeHeatmapDocumentPanel,
        x: Int,
        y: Int,
    ) {
        for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
            canvas.dispatchEvent(
                MouseEvent(
                    canvas,
                    id,
                    0,
                    MouseEvent.BUTTON1_DOWN_MASK.takeIf {
                        id == MouseEvent.MOUSE_PRESSED
                    } ?: 0,
                    x,
                    y,
                    1,
                    false,
                    MouseEvent.BUTTON1,
                ),
            )
        }
    }

    fun `test clicking code or histogram focuses the block at reading zoom in place and Back returns`() {
        val code = (1..150).joinToString("\n") { "line $it" }
        val block = HeatBlock("B.txt", "/root/B.txt", "target", null, 70..75, "target")
        val files =
            listOf(
                HeatFile("A.txt", "/root/A.txt", (1..10).joinToString("\n") { "line $it" }, emptyList()),
                HeatFile(block.filePath, block.absolutePath, code, listOf(block)),
            )
        val canvas = CodeHeatmapDocumentPanel(null, null) {}.apply { animated = false }
        try {
            canvas.setSize(600, 900)
            canvas.setFiles(files)
            canvas.applyScores(HeatScores(scores = mapOf(block.id to 0.9)))
            val selected = mutableListOf<HeatBlock>()
            canvas.selected = { selected += it }
            val bounds = canvas.blockBounds(block)!!
            for (clickHistogram in listOf(false, true)) {
                canvas.zoomTo(0.4)
                val start = canvas.camera
                // Click one line into the block, in the code or on its histogram bar.
                val documentX = if (clickHistogram) bounds.x + bounds.width + 40.0 else bounds.x + 30.0
                val documentY = bounds.y + 20.0
                val screen =
                    start.toScreen(
                        java.awt.geom.Point2D
                            .Double(documentX, documentY),
                    )
                assertTrue("$screen", screen.y in 0.0..700.0)
                click(canvas, screen.x.toInt(), screen.y.toInt())

                val focused = canvas.camera
                assertEquals(DeepTopicsZoom.FOCUS, focused.zoom)
                // The block fits, so the line that was clicked stays at the same height on screen while it grows.
                val clicked = start.toDocument(java.awt.Point(screen.x.toInt(), screen.y.toInt()))
                assertEquals(screen.y.toInt().toDouble(), focused.toScreen(clicked).y, 0.01)
                assertEquals(listOf(block), selected.distinct())

                canvas.back()
                assertEquals(start, canvas.camera)
                assertFalse(canvas.hasReturnPoint)
            }
        } finally {
            canvas.dispose()
        }
    }

    fun `test plain wheel scrolls and ctrl wheel zooms around the pointer`() {
        val code = (1..300).joinToString("\n") { "line $it" }
        val canvas = CodeHeatmapDocumentPanel(null, null) {}.apply { animated = false }
        try {
            canvas.setSize(600, 300)
            canvas.setFiles(listOf(HeatFile("A.txt", "/root/A.txt", code, emptyList())))
            canvas.dispatchEvent(
                java.awt.event.MouseWheelEvent(
                    canvas,
                    MouseEvent.MOUSE_WHEEL,
                    0,
                    0,
                    100,
                    100,
                    0,
                    false,
                    java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL,
                    3,
                    2,
                ),
            )
            assertTrue(canvas.camera.y > 0)
            val before = canvas.camera
            val pointer = java.awt.Point(200, 150)
            val under = before.toDocument(pointer)
            canvas.dispatchEvent(
                java.awt.event.MouseWheelEvent(
                    canvas,
                    MouseEvent.MOUSE_WHEEL,
                    0,
                    MouseEvent.CTRL_DOWN_MASK,
                    pointer.x,
                    pointer.y,
                    0,
                    false,
                    java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL,
                    3,
                    1,
                ),
            )
            assertTrue(canvas.camera.zoom < before.zoom)
            val after = canvas.camera.toDocument(pointer)
            assertEquals(under.x, after.x, 0.01)
            assertEquals(under.y, after.y, 0.01)
        } finally {
            canvas.dispose()
        }
    }

    fun `test asking scores every block, sorts files by their best block and jumps to hits`() {
        var asked = 0
        val view =
            CodeHeatmapView(null, decisions = {
                { request ->
                    asked += request.questions.size
                    val answers =
                        request.questions.mapValues { (_, question) ->
                            val code =
                                question.instructions.asJsonObject
                                    .getAsJsonObject("block")["code"]
                                    .asString
                            DecisionAnswer.Noul(if ("retry" in code) 0.9 else 0.1)
                        }
                    DecisionResponse("jev", answers, DecisionUsage(1, 1))
                }
            })
        Disposer.register(testRootDisposable, view)
        view.updateFiles(
            listOf(
                codeFile("A.txt", "alpha\nbeta\ngamma\ndelta"),
                codeFile("B.txt", "retry once\nretry twice\nretry again"),
            ),
        )
        view.ask("Where are retries?")
        waitFor { !view.isRunning() && asked == 2 }

        val panel = descendants(view.component).filterIsInstance<CodeHeatmapDocumentPanel>().single()
        assertEquals(listOf("B.txt", "A.txt"), panel.files.map { it.filePath })
        val status = descendants(view.component).filterIsInstance<JLabel>().single { it.name == "code-heatmap-status" }.text
        assertTrue(status, "1 of 2 blocks ≥ 50%" in status)

        // Asking again reuses the cached answers.
        view.ask("Where are  retries?")
        waitFor { !view.isRunning() }
        assertEquals(2, asked)

        view.jump(1)
        val jumped = descendants(view.component).filterIsInstance<JLabel>().single { it.name == "code-heatmap-status" }.text
        assertTrue(jumped, "hit 1" in jumped)
    }
}
