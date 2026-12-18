package dev.insight.ui

import com.google.gson.JsonParser
import dev.insight.apilog.ApiLogStructuredView
import dev.insight.callgraph.CallGraphCanvas
import dev.insight.codereview.CodeFile
import dev.insight.diff.DiffReviewSourceControls
import dev.insight.diff.ReviewDiffMode
import dev.insight.diff.ReviewDiffRequest
import dev.insight.diff.ReviewFile
import dev.insight.graph.CallGraph
import dev.insight.graph.CallGraphEdge
import dev.insight.graph.CallGraphNode
import dev.insight.graph.RelationKind
import dev.insight.graph.SymbolKind
import dev.insight.review.LineChartMetric
import dev.insight.review.RadarAxis
import dev.insight.review.RadarChart
import dev.insight.review.RadarLines
import dev.insight.review.RadarSeries
import dev.insight.review.ReviewLineChart
import dev.insight.review.ReviewSummaries
import dev.insight.review.buildSummaryTree
import dev.insight.review.ui.CameraCanvas
import dev.insight.review.ui.CameraKeys
import dev.insight.review.ui.ChangeSummariesPanel
import dev.insight.review.ui.ChangeSummariesViewState
import dev.insight.review.ui.ChangeSummaryActions
import dev.insight.review.ui.ChangeSummarySplitPanel
import dev.insight.review.ui.CircleChartPanel
import dev.insight.review.ui.RadarChartPanel
import dev.insight.review.ui.SummariesCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.FocusEvent
import java.awt.geom.Rectangle2D
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.SwingConstants

class KeyboardAccessibilityTest {
    private fun press(
        component: JComponent,
        stroke: String,
    ) {
        val ks = KeyStroke.getKeyStroke(stroke)
        val actionKey =
            component.getInputMap(JComponent.WHEN_FOCUSED).get(ks)
                ?: component.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(ks)
        assertNotNull("Expected binding for $stroke on ${component.javaClass.simpleName}", actionKey)
        val action = component.actionMap.get(actionKey)
        assertNotNull("Expected action $actionKey for $stroke", action)
        action.actionPerformed(ActionEvent(component, ActionEvent.ACTION_PERFORMED, null))
    }

    private fun descendants(root: Container): List<Component> =
        root.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }

    @Test
    fun testItemNavigationSupportsPageUpAndPageDown() {
        assertEquals(5, stepIndex(0, 12, ItemStep.PAGE_NEXT, pageSize = 5))
        assertEquals(11, stepIndex(9, 12, ItemStep.PAGE_NEXT, pageSize = 5))
        assertEquals(4, stepIndex(9, 12, ItemStep.PAGE_PREVIOUS, pageSize = 5))
        assertEquals(0, stepIndex(2, 12, ItemStep.PAGE_PREVIOUS, pageSize = 5))
        assertEquals(0, stepIndex(-1, 12, ItemStep.PAGE_NEXT, pageSize = 5))
        assertEquals(11, stepIndex(-1, 12, ItemStep.PAGE_PREVIOUS, pageSize = 5))

        var current = -1
        val activated = mutableListOf<Int>()
        val component =
            object : AccessibleCanvas() {}.itemNavigation(
                count = { 12 },
                current = { current },
                moveTo = { current = it },
                pageSize = { 4 },
                activate = { activated += it },
            )
        press(component, "PAGE_DOWN")
        assertEquals(0, current)
        press(component, "PAGE_DOWN")
        assertEquals(4, current)
        press(component, "END")
        assertEquals(11, current)
        press(component, "PAGE_UP")
        assertEquals(7, current)
        press(component, "ENTER")
        press(component, "SPACE")
        assertEquals(listOf(7, 7), activated)
    }

    @Test
    fun testRadarChartPanelSupportsKeyboardNavigationAndActivation() {
        val axes =
            listOf("a.kt", "b.kt", "c.kt").map { path ->
                RadarAxis(path, path, path, listOf(CodeFile(path, "/repo/$path", "x\n")), RadarLines(3, 1, 2), path = path)
            }
        val chart = RadarChart(axes, listOf(RadarSeries.ADDED, RadarSeries.REMOVED), levels = 1, level = 0)
        val opened = mutableListOf<String>()
        var isolated: RadarSeries? = null
        val radar =
            RadarChartPanel(
                chart = chart,
                availableWidth = 600,
                zoom = 1.0,
                logarithmic = false,
                openFile = { opened += it },
                selectSeries = { isolated = it },
            )
        assertTrue(radar.isFocusable)
        assertEquals("Radar chart", radar.accessibleContext.accessibleName)

        press(radar, "RIGHT")
        press(radar, "ENTER")
        assertEquals(listOf("a.kt"), opened)

        press(radar, "END")
        press(radar, "SPACE")
        assertEquals(RadarSeries.REMOVED, isolated)

        press(radar, "HOME")
        press(radar, "ENTER")
        assertEquals(listOf("a.kt", "a.kt"), opened)
    }

    @Test
    fun testCircleChartPanelSupportsHomeEndPageKeysAndSpace() {
        val files = (1..7).map { CodeFile("src/f$it.kt", "/repo/src/f$it.kt", "line\n".repeat(it)) }
        val chart = ReviewLineChart(buildSummaryTree(files), LineChartMetric.LINES)
        val opened = mutableListOf<String>()
        val panel = CircleChartPanel(chart, "", "Project", 400, navigate = {}, open = { opened += it })
        assertTrue(panel.isFocusable)

        panel.focusListeners.forEach { it.focusGained(FocusEvent(panel, FocusEvent.FOCUS_GAINED)) }
        assertNotNull(
            panel.canvas.current
                ?.entry
                ?.path,
        )

        val srcPanel = CircleChartPanel(chart, "src", "Project", 400, navigate = {}, open = { opened += it })
        press(srcPanel, "END")
        val lastPath =
            srcPanel.canvas.current
                ?.entry
                ?.path
        assertNotNull(lastPath)
        press(srcPanel, "HOME")
        val firstPath =
            srcPanel.canvas.current
                ?.entry
                ?.path
        assertNotNull(firstPath)
        assertTrue(firstPath != lastPath)
        press(srcPanel, "PAGE_DOWN")
        assertNotNull(srcPanel.canvas.current)
        press(srcPanel, "SPACE")
        assertEquals(1, opened.size)
    }

    @Test
    fun testCallGraphCanvasSupportsScrollableTabSelectionAndZoom() {
        val selected = mutableListOf<Int?>()
        val opened = mutableListOf<Int>()
        val canvas = CallGraphCanvas(onSelect = { selected += it }, onOpen = { opened += it })
        val nodes =
            listOf(
                CallGraphNode(0, "alpha", "A", "a.kt", 0, true, SymbolKind.FUNCTION, "a.kt"),
                CallGraphNode(1, "beta", "B", "b.kt", 1, true, SymbolKind.FUNCTION, "b.kt"),
            )
        canvas.show(CallGraph(nodes, setOf(CallGraphEdge(0, 1, RelationKind.CALL)), truncated = false))
        val scroll = JScrollPane(canvas).apply { setSize(300, 200) }
        scroll.doLayout()

        assertEquals(40, canvas.getScrollableUnitIncrement(Rectangle(0, 0, 300, 200), SwingConstants.VERTICAL, 1))
        assertTrue(canvas.getScrollableBlockIncrement(Rectangle(0, 0, 300, 200), SwingConstants.VERTICAL, 1) > 40)
        assertTrue(canvas.getFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS).isNotEmpty())

        press(canvas, "TAB")
        assertEquals(0, canvas.selected)
        press(canvas, "TAB")
        assertEquals(1, canvas.selected)
        press(canvas, "SPACE")
        assertEquals(listOf(1), opened)
        press(canvas, "ESCAPE")
        assertNull(canvas.selected)

        val beforeZoom = canvas.zoom
        press(canvas, "ctrl EQUALS")
        assertTrue(canvas.zoom > beforeZoom)
        press(canvas, "ctrl 0")
        assertEquals(1.0, canvas.zoom, 1e-6)
    }

    @Test
    fun testChangeSummarySplitAndOutlinePanelsSupportKeyboardNavigation() {
        val files = listOf("src/a.kt", "src/b.kt", "docs/c.md").map { ReviewFile(it, "/repo/$it", null, "modified", "-a\n+b\n", "1") }
        val tree = buildSummaryTree(files)
        val summaries = ReviewSummaries(tree, tree.nodes.associate { it.id to "Summary for ${it.path}" })
        val card = SummariesCard(summaries, false, true)
        val toggled = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val state = ChangeSummariesViewState()
        val actions =
            ChangeSummaryActions(
                toggle = { toggled += it },
                select = { opened += it },
                openFile = { opened += it },
                showDiffCard = null,
            )

        val split = ChangeSummarySplitPanel(card, state, 1.0, actions)
        val splitTree = split.withTree(JScrollPane(split.summariesColumn), 800, 240, 0, {}, {})
        val treeRows = descendants(splitTree).first { it.name == "summary-split-tree" } as JComponent
        assertTrue(treeRows.isFocusable)
        press(treeRows, "HOME")
        press(treeRows, "DOWN")
        press(treeRows, "ENTER")
        assertTrue(opened.isNotEmpty() || toggled.isNotEmpty())

        opened.clear()
        val outline = ChangeSummariesPanel(card, state, 600, 1.0, actions)
        assertTrue(outline.isFocusable)
        press(outline, "HOME")
        press(outline, "END")
        press(outline, "UP")
        press(outline, "SPACE")
        assertTrue(toggled.isNotEmpty() || opened.isNotEmpty())
    }

    @Test
    fun testCameraKeysDoNotHijackSliderOrButton() {
        val canvas =
            object : CameraCanvas() {
                override val contentSize = Dimension(1000, 1000)

                override fun paintDocument(
                    g: Graphics2D,
                    visible: Rectangle2D,
                    zoom: Double,
                ) = Unit
            }
        val slider = JSlider(0, 100, 50)
        val button = JButton("Run")
        val host =
            JPanel(BorderLayout()).apply {
                add(slider, BorderLayout.NORTH)
                add(button, BorderLayout.SOUTH)
                add(canvas, BorderLayout.CENTER)
            }
        val keys = CameraKeys(host)
        keys.target = canvas
        val action = host.actionMap.get("document-down")
        assertNotNull(action)
        assertFalse(action.isEnabled)
        keys.dispose()
    }

    @Test
    fun testApiLogStructuredViewAndDiffSourceControlsKeyboardBindings() {
        val view = ApiLogStructuredView()
        val json = JsonParser.parseString("""{"request":{"model":"test"},"response":{"ok":true}}""")
        view.show(json)
        val toggles = descendants(view).filterIsInstance<JToggleButton>()
        assertEquals(2, toggles.size)
        assertFalse(toggles[0].isSelected)
        press(toggles[0], "RIGHT")
        assertTrue(toggles[0].isSelected)
        press(toggles[0], "LEFT")
        assertFalse(toggles[0].isSelected)

        val applied = mutableListOf<ReviewDiffRequest>()
        val controls = DiffReviewSourceControls { applied += it }
        controls.setRepositories(listOf(dev.insight.diff.ReviewRepository("/repo", listOf("HEAD", "HEAD^"))))
        val modeCombo = descendants(controls).first { it.name == "diffMode" } as JComboBox<*>
        modeCombo.selectedItem = ReviewDiffMode.REVISIONS
        val baseCombo = descendants(controls).first { it.name == "diffBase" } as JComboBox<*>
        (baseCombo.editor.editorComponent as JTextField).postActionEvent()
        assertEquals(1, applied.size)
        assertEquals(ReviewDiffMode.REVISIONS, applied.single().mode)
    }
}
