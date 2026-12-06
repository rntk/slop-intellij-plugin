package dev.insight.codereview

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.decisions.DecisionAnswer
import dev.insight.decisions.DecisionResponse
import dev.insight.decisions.DecisionUsage
import dev.insight.review.ui.CodeHeatmapDocumentPanel
import dev.insight.review.ui.DeepTopicsDocumentNavigation
import dev.insight.review.ui.HeatScores
import dev.insight.review.ui.SourceTextView
import dev.insight.ui.layoutZoomContent
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.event.MouseEvent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingUtilities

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

    fun `test histogram ruler stays aligned with the file heading when zoomed out and scrolled`() {
        val code = (1..100).joinToString("\n") { "line $it" }
        val file = HeatFile("A.txt", "/root/A.txt", code, emptyList())
        val reading = CodeHeatmapDocumentPanel(listOf(file), 1.0, null, null) {}
        val overview = CodeHeatmapDocumentPanel(listOf(file), DeepTopicsZoom.MIN, null, null) {}
        val readingRuler = descendants(reading).single { it.name == "heat-ruler:0" }
        val overviewRuler = descendants(overview).single { it.name == "heat-ruler:0" }
        assertTrue(overviewRuler.font.size2D >= readingRuler.font.size2D)

        val section = overview.components.single { it.name == "heat-file:/root/A.txt" } as Container
        section.doLayout()
        val heading = section.getComponent(0)
        assertEquals(heading.bounds.y, overviewRuler.bounds.y)
        assertEquals(heading.height, overviewRuler.height)

        overview.updateStickyHeaders(50)
        assertEquals(50, heading.y)
        assertEquals(heading.y, overviewRuler.y)
        overviewRuler.parent.doLayout()
        assertEquals(heading.y, overviewRuler.y)
    }

    fun `test clicking code and histogram focuses the block in the rebuilt heatmap`() {
        val code = (1..150).joinToString("\n") { "line $it" }
        val block = HeatBlock("B.txt", "/root/B.txt", "target", null, 70..75, "target")
        val files =
            listOf(
                HeatFile("A.txt", "/root/A.txt", code, emptyList()),
                HeatFile(block.filePath, block.absolutePath, code, listOf(block)),
            )
        val host = JPanel(BorderLayout()).apply { setSize(600, 220) }
        lateinit var navigation: DeepTopicsDocumentNavigation
        lateinit var document: CodeHeatmapDocumentPanel
        lateinit var scroll: JScrollPane

        fun rebuild() {
            document = CodeHeatmapDocumentPanel(files, navigation.zoom, null, null) {}
            document.codeClickDelay = 0
            document.applyScores(HeatScores(scores = mapOf(block.id to 0.9)))
            val padded = JPanel(BorderLayout()).apply { add(document) }
            scroll = JScrollPane(padded)
            host.removeAll()
            host.add(scroll)
            navigation.attach(scroll)
            layoutZoomContent(host)
        }
        navigation = DeepTopicsDocumentNavigation(host, ::rebuild, {}).apply { animated = false }
        try {
            rebuild()
            for (clickHistogram in listOf(false, true)) {
                navigation.zoomTo(0.4)
                val source =
                    descendants(document).filterIsInstance<SourceTextView>().single {
                        it.name ==
                            "heat-source:${block.absolutePath}"
                    }
                val rail = document.components.single { it.name == "heat-rail:1" }
                val target = if (clickHistogram) rail else source
                val lineY = source.lineTop(block.lines.first) + 1
                val click = SwingUtilities.convertPoint(source, 0, lineY, target)
                val viewY = SwingUtilities.convertPoint(source, 0, lineY, scroll.viewport.view).y
                scroll.viewport.viewPosition = Point(0, viewY - 100)
                val x = if (clickHistogram) rail.width / 3 else 10
                target.dispatchEvent(MouseEvent(target, MouseEvent.MOUSE_CLICKED, 0, 0, x, click.y, 1, false, MouseEvent.BUTTON1))
                waitFor { navigation.zoom == DeepTopicsZoom.FOCUS }
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

                val focused = document.blockBounds(block)!!
                val top = SwingUtilities.convertPoint(document, 0, focused.y, scroll.viewport.view).y
                assertEquals(target.name, top - document.focusTopInset(1), scroll.viewport.viewPosition.y)
            }
        } finally {
            navigation.dispose()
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
