package dev.insight.diff

import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import dev.insight.callgraph.LineChange
import dev.insight.codereview.DeepTopicsKey
import dev.insight.model.ReviewFile
import dev.insight.review.ui.CameraCanvas
import dev.insight.review.ui.PillComboBox
import dev.insight.review.ui.clickAt
import dev.insight.review.ui.paintOnce
import dev.insight.testing.descendants
import dev.insight.ui.UiMotion
import dev.insight.ui.firstItem
import org.junit.Assert.assertNotEquals
import java.awt.AWTKeyStroke
import java.awt.Component
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import java.awt.event.ComponentEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Point2D
import java.awt.image.BufferedImage
import javax.swing.AbstractButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JScrollBar
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import kotlin.math.abs

class MovesDocumentViewTest : BasePlatformTestCase() {
    private val opened = mutableListOf<String>()
    private val contexts = mutableListOf<MoveContext>()
    private val viewed = mutableSetOf<String>()
    private var onlyUnviewed = false
    private val checks = MoveChecks()
    private val asked = mutableListOf<List<MoveSelection>>()
    private val state = MovesDocumentState()
    private val actions =
        MovesDocumentActions(
            open = { opened += it },
            context = { item, _: RelativePoint, _ -> contexts += item },
            isViewed = { { it in viewed } },
            setViewed = { paths, value ->
                if (value) viewed += paths else viewed -= paths.toSet()
                views.forEach { it.viewedChanged() }
            },
            onlyUnviewed = { onlyUnviewed },
            setOnlyUnviewed = { onlyUnviewed = it },
            checks = checks,
            verify = { asked += it },
        )
    private val views = mutableListOf<MovesDocumentView>()

    override fun tearDown() {
        try {
            views.forEach(Disposer::dispose)
        } finally {
            super.tearDown()
        }
    }

    private fun view(
        files: List<ReviewFile> = movesDocumentFiles(),
        moves: CodeMoves? = codeMoves(files),
        height: Int = 700,
    ): MovesDocumentView =
        MovesDocumentView(null, state, actions).also {
            views += it
            it.show(files, moves)
            it.setSize(1400, height)
            layOut(it)
        }

    private fun layOut(component: Container) {
        component.doLayout()
        component.components.filterIsInstance<Container>().forEach(::layOut)
    }

    private val MovesDocumentView.shown: MovesDocumentPanel get() = panel!!

    private fun MovesDocumentPanel.top(
        index: Int,
        side: MoveSide,
    ): Double = screenSpan(index, side).top

    private fun MovesDocumentPanel.screenSpan(
        index: Int,
        side: MoveSide,
    ): MoveSpan = endOf(index, side)!!.span

    private val MovesDocumentPanel.clearTop: Double get() = mainPane.stickyInset(mainPane.camera.zoom)

    private fun assertAligned(
        panel: MovesDocumentPanel,
        index: Int,
    ) {
        assertEquals("Move $index", panel.top(index, MoveSide.MAIN), panel.top(index, MoveSide.RELATED), 1e-6)
        assertTrue("Move $index is clear of the sticky header", panel.top(index, MoveSide.MAIN) >= panel.clearTop)
        assertTrue("Move $index is in view", panel.top(index, MoveSide.MAIN) < panel.viewHeight - 20)
        assertTrue(panel.mainPane.camera.zoom >= 1.0)
        assertEquals(panel.mainPane.camera.zoom, panel.relatedPane.camera.zoom, 0.0)
        assertEquals(index, panel.selectedIndex())
    }

    private fun cameras(panel: MovesDocumentPanel) = panel.mainPane.camera to panel.relatedPane.camera

    private fun wheel(
        canvas: Component,
        rotation: Int,
        y: Int = 200,
        control: Boolean = false,
    ) = canvas.dispatchEvent(
        MouseWheelEvent(
            canvas,
            MouseEvent.MOUSE_WHEEL,
            0,
            if (control) MouseEvent.CTRL_DOWN_MASK else 0,
            100,
            y,
            0,
            false,
            MouseWheelEvent.WHEEL_UNIT_SCROLL,
            3,
            rotation,
        ),
    )

    private fun <T : Component> MovesDocumentView.named(name: String): T {
        @Suppress("UNCHECKED_CAST")
        return descendants(this).single { it.name == name } as T
    }

    private fun MovesDocumentView.position() = named<JLabel>("moves-document-position").text

    fun testOpensWithTheFirstMoveAlignedAndEveryMoveCanBeAligned() {
        val view = view()
        val panel = view.shown
        assertEquals("app/orders/OrderService.kt", state.mainPath)
        assertEquals(listOf("app/orders/OrderValidator.kt", "app/orders/OrderFormat.kt"), panel.relatedPane.sectionPaths())
        assertAligned(panel, 0)
        assertEquals("Move 1 of 4", view.position())
        // The first block starts its file and lands at the end of the other; the last one ends its file and starts the other.
        val first = panel.items.first().block
        val last = panel.items.last().block
        assertEquals(1, first.fromLines.first)
        assertTrue(last.fromLines.last >= 300)
        assertEquals(1, last.toLines.first)
        for (index in 1..3) {
            view.named<AbstractButton>("moves-document-next").doClick()
            assertAligned(panel, index)
        }
        assertEquals("Move 4 of 4", view.position())
        assertFalse(view.named<AbstractButton>("moves-document-next").isEnabled)
        assertSame("The canvas takes the keyboard first", panel.mainPane, view.firstItem())
    }

    fun testClickingARibbonABandAndAChipAligns() {
        val panel = view().shown
        panel.mainPane.zoomTo(0.1)
        assertEquals("Zoomed out, everything is linked in view", emptyList<Any>(), panel.gutter.chipAreas())
        val ribbon = panel.gutter.ribbons().single { it.block == 2 }
        val middle = ribbon.at(20.0, panel.gutter.width.toDouble()).middle
        clickAt(panel.gutter, Point2D.Double(20.0, middle))
        assertAligned(panel, 2)

        panel.mainPane.zoomTo(0.1)
        val band = panel.screenSpan(1, MoveSide.RELATED).middle
        clickAt(panel.relatedPane, Point2D.Double(60.0, band))
        assertAligned(panel, 1)

        panel.align(0, null, null)
        val before = panel.top(0, MoveSide.MAIN)
        assertTrue(before > 0)
        // Scrolled apart, the target's end leaves the view and gets a chip.
        panel.setScrollTogether(false)
        wheel(panel.relatedPane, -40)
        val (chip, area) = panel.gutter.chipAreas().single { it.first.blocks == listOf(0) }
        assertEquals(MoveSide.RELATED to MoveEdge.BELOW, chip.side to chip.edge)
        clickAt(panel.gutter, Point2D.Double(area.centerX, area.centerY))
        assertAligned(panel, 0)
        assertEquals("What was in view stayed", before, panel.top(0, MoveSide.MAIN), 1e-6)
    }

    fun testAClickedRowKeepsItsHeight() {
        val panel = view().shown
        panel.align(1, null, null)
        wheel(panel.mainPane, -3)
        panel.setScrollTogether(false)
        wheel(panel.relatedPane, 5)
        val before = panel.top(1, MoveSide.MAIN)
        clickAt(panel.mainPane, Point2D.Double(200.0, before + 5))
        assertAligned(panel, 1)
        assertEquals(before, panel.top(1, MoveSide.MAIN), 1e-6)
    }

    fun testBackAndASecondClickRestoreBothPanes() {
        val panel = view().shown
        panel.mainPane.zoomTo(0.4)
        val before = cameras(panel)
        val chosen = panel.selectedIndex()

        fun clickBand() = clickAt(panel.mainPane, Point2D.Double(60.0, panel.screenSpan(2, MoveSide.MAIN).middle))
        panel.step(1)
        panel.step(1)
        assertAligned(panel, 2)
        panel.mainPane.back()
        assertAligned(panel, 1)
        panel.relatedPane.back()
        assertEquals(before, cameras(panel))
        assertEquals(chosen, panel.selectedIndex())

        clickAt(panel.mainPane, Point2D.Double(60.0, panel.screenSpan(0, MoveSide.MAIN).middle))
        assertAligned(panel, 0)
        clickAt(panel.mainPane, Point2D.Double(60.0, panel.screenSpan(0, MoveSide.MAIN).top + 3))
        assertEquals("A second click returns", before, cameras(panel))
        panel.align(2, null, null)
        clickBand()
        assertEquals(before, cameras(panel))
        while (panel.canGoBack()) panel.goBack()
        assertEquals("The first step back is the overview", 0.25, panel.mainPane.camera.zoom, 0.0)
        assertNull(panel.selectedIndex())
    }

    fun testZoomIsSharedAndKeepsMovesAligned() {
        val panel = view().shown
        panel.align(1, null, null)

        fun assertInStep() {
            assertEquals(panel.mainPane.camera.zoom, panel.relatedPane.camera.zoom, 0.0)
            assertEquals(panel.top(1, MoveSide.MAIN), panel.top(1, MoveSide.RELATED), 1e-6)
        }
        for (canvas in listOf<CameraCanvas>(panel.mainPane, panel.relatedPane)) {
            panel.align(1, null, null)
            val zoom = canvas.camera.zoom
            wheel(canvas, -2, y = 90, control = true)
            assertTrue(canvas.camera.zoom > zoom)
            assertInStep()
            canvas.zoomTo(canvas.targetZoom * 1.2)
            assertInStep()
            canvas.zoomTo(0.2)
            assertEquals(panel.mainPane.camera.zoom, panel.relatedPane.camera.zoom, 0.0)
            // Zoomed out, a document that fits stays at its top; the alignment is back once both can scroll.
            canvas.zoomTo(1.5)
            repeat(200) { if (minOf(panel.mainPane.camera.y, panel.relatedPane.camera.y) <= 0.0) wheel(canvas, 1) }
            assertInStep()
        }
        panel.setScrollTogether(false)
        wheel(panel.relatedPane, 4, control = true)
        assertEquals(panel.mainPane.camera.zoom, panel.relatedPane.camera.zoom, 0.0)
    }

    fun testScrollingTogetherKeepsTheAlignmentAfterHittingAnEnd() {
        val panel = view().shown
        for (index in listOf(0, 3)) {
            panel.align(index, null, null)
            val before = cameras(panel)
            for ((canvas, rotation) in listOf(panel.mainPane to 1, panel.relatedPane to 1, panel.mainPane to -1)) {
                repeat(20) { wheel(canvas, 25 * rotation) }
                val (source, target) = cameras(panel)
                assertTrue("One document is at an end", source.y - before.first.y != target.y - before.second.y)
                val back =
                    (1..400).any {
                        wheel(canvas, -rotation)
                        abs(panel.top(index, MoveSide.MAIN) - panel.top(index, MoveSide.RELATED)) < 1e-6
                    }
                assertTrue("Move $index is aligned again", back)
                panel.align(index, null, null)
            }
        }
        panel.align(1, null, null)
        for (key in listOf(DeepTopicsKey.DOWN, DeepTopicsKey.PAGE_DOWN, DeepTopicsKey.UP)) {
            panel.relatedPane.navigate(key)
            assertEquals(key.name, panel.top(1, MoveSide.MAIN), panel.top(1, MoveSide.RELATED), 1e-6)
        }
        panel.mainPane.navigate(DeepTopicsKey.END)
        panel.mainPane.navigate(DeepTopicsKey.HOME)
        assertEquals(0.0, panel.mainPane.camera.y, 1e-6)

        panel.setScrollTogether(false)
        val still = panel.mainPane.camera
        wheel(panel.relatedPane, 3)
        assertEquals(still, panel.mainPane.camera)
        wheel(panel.gutter, 3)
        assertTrue("The gutter scrolls both", panel.mainPane.camera.y > still.y)
    }

    fun testFlightsAreInStepAndEndAligned() {
        val previous = UiMotion.reducedMotionOverride
        val panel = view().shown
        try {
            UiMotion.reducedMotionOverride = false
            panel.mainPane.animated = true
            panel.relatedPane.animated = true
            panel.align(3, null, null)
            assertTrue(panel.isFlying)
            assertEquals(panel.mainPane.camera.zoom, panel.relatedPane.camera.zoom, 0.0)
            // Scrolling on the way lands first, so the alignment holds.
            wheel(panel.mainPane, 1)
            assertFalse(panel.isFlying)
            assertEquals(panel.top(3, MoveSide.MAIN), panel.top(3, MoveSide.RELATED), 1e-6)

            UiMotion.reducedMotionOverride = true
            panel.align(0, null, null)
            assertFalse(panel.isFlying)
            assertAligned(panel, 0)
        } finally {
            UiMotion.reducedMotionOverride = previous
        }
    }

    fun testSwitchingTheFileStartsAtItsFirstMoveAndRebuildsKeepThePlace() {
        val files = movesDocumentFiles()
        val moves = codeMoves(files)
        val view = view(files, moves)
        view.shown.align(2, null, null)
        @Suppress("UNCHECKED_CAST")
        val choice = view.named<PillComboBox<DocumentFile>>("moves-document-file")
        assertEquals(moves.documentFiles().map { it.path }, (0 until choice.itemCount).map { choice.getItemAt(it).path })
        // The second file is itself a destination of the first.
        choice.selectedIndex = 1
        layOut(view)
        assertEquals("app/orders/OrderValidator.kt", state.mainPath)
        assertAligned(view.shown, 0)
        assertEquals("Move 1 of 4", view.position())
        view.shown.mainPane.back()
        assertFalse("Another file's places are gone", view.shown.canGoBack())

        view.chooseFile("app/orders/OrderService.kt")
        layOut(view)
        view.shown.align(2, null, null)
        view.shown.setScrollTogether(false)
        wheel(view.shown.relatedPane, 2)
        val place = cameras(view.shown)
        val rebuilt = view(files, codeMoves(files))
        assertNotSame(view.shown, rebuilt.shown)
        assertEquals(place, cameras(rebuilt.shown))
        assertEquals("Move 3 of 4", rebuilt.position())
        assertFalse(rebuilt.named<JCheckBox>("moves-document-together").isSelected)
        val same = rebuilt.shown
        rebuilt.show(files, codeMoves(files))
        assertSame("Nothing new, nothing rebuilt", same, rebuilt.shown)
    }

    fun testAChangedLayoutRealignsTheSelectedMove() {
        val files = movesDocumentFiles()
        val moves = codeMoves(files)
        val view = view(files, moves)
        view.shown.align(3, null, null)
        val block = view.shown.items[3].block
        assertEquals("app/orders/OrderFormat.kt", block.to)

        // Hiding the first destination takes away everything above the selected move.
        viewed += "app/orders/OrderValidator.kt"
        view.named<JCheckBox>("moves-document-only-unviewed").doClick()
        layOut(view)
        assertEquals(listOf(block.to), view.shown.relatedPane.sectionPaths())
        assertEquals(block, view.shown.items[view.shown.selectedIndex()!!].block)
        assertAligned(view.shown, 0)
        view.named<JCheckBox>("moves-document-only-unviewed").doClick()
        layOut(view)
        assertAligned(view.shown, 3)

        // A refresh that makes the first destination longer pushes the selected move down.
        val longer =
            files.map {
                if (it.path == "app/orders/OrderValidator.kt") it.copy(patch = it.patch + "\n context".repeat(200)) else it
            }
        view.show(longer, moves)
        layOut(view)
        assertAligned(view.shown, 3)
        val place = cameras(view.shown)
        view.show(longer + movesFile("Other.kt", listOf('+' to "val a = 1\n")), moves)
        layOut(view)
        assertEquals("Files not shown don't matter", place, cameras(view.shown))
    }

    fun testReleasingLetsGoOfTheComparison() {
        val view = view()
        view.shown.align(2, null, null)
        val place = state.cameras
        view.release()
        assertEquals(0, view.componentCount)
        for (name in listOf("panel", "filterBox", "moves", "visible")) {
            val field = MovesDocumentView::class.java.getDeclaredField(name).apply { isAccessible = true }
            assertNull(name, field.get(view))
        }
        val files = MovesDocumentView::class.java.getDeclaredField("files").apply { isAccessible = true }
        assertEquals(emptyList<ReviewFile>(), files.get(view))

        val again = movesDocumentFiles()
        view.show(again, codeMoves(again))
        layOut(view)
        assertEquals(place, state.cameras)
        assertEquals(2, view.shown.selectedIndex())
    }

    fun testResizingUpdatesTheScrollbarsWithoutMovingTheCamera() {
        val view = view()
        val panel = view.shown
        val pane = panel.relatedPane
        val bar = descendants(pane.parent as Container).filterIsInstance<JScrollBar>().single { it.orientation == JScrollBar.HORIZONTAL }

        fun resize(width: Int) {
            view.setSize(width, 700)
            layOut(view)
            pane.dispatchEvent(ComponentEvent(pane, ComponentEvent.COMPONENT_RESIZED))
        }
        resize(4000)
        val camera = pane.camera
        assertFalse("Everything fits", bar.isEnabled)
        resize(600)
        assertEquals(camera, pane.camera)
        assertTrue("The code is wider than the pane", bar.isEnabled)
        assertEquals(pane.width, bar.visibleAmount)
    }

    private fun clickViewed(
        pane: MovesDocumentPane,
        path: String,
    ) {
        paintOnce(pane)
        val area = pane.viewedSwitchArea(path)!!
        clickAt(pane, Point2D.Double(area.centerX, area.centerY))
    }

    fun testFilesOnBothSidesCanBeMarkedAsViewed() {
        val panel = view().shown
        val main = panel.mainPane.sectionPaths().single()
        val related = panel.relatedPane.fileInView()!!
        val before = cameras(panel)
        clickViewed(panel.mainPane, main)
        assertEquals(setOf(main), viewed)
        clickViewed(panel.relatedPane, related)
        assertEquals(setOf(main, related), viewed)
        clickViewed(panel.mainPane, main)
        assertEquals(setOf(related), viewed)
        assertEquals("Marking doesn't move the documents", before, cameras(panel))
        assertTrue("Nor opens a diff", opened.isEmpty())
    }

    fun testAllShownFilesCanBeMarkedAsViewedAtOnce() {
        val files = movesDocumentFiles() + movesFile("Other.kt", listOf('-' to "val a = 1\n"))
        val view = view(files)
        val shown = (view.shown.mainPane.sectionPaths() + view.shown.relatedPane.sectionPaths()).toSet()
        val button = view.named<AbstractButton>("moves-document-mark-all")
        assertEquals("Mark all viewed", button.text)
        view.shown.mainPane.toggleViewed(shown.first())
        assertEquals("Some are still unviewed", "Mark all viewed", button.text)
        button.doClick()
        assertEquals("Files not shown stay unviewed", shown, viewed)
        assertEquals("Mark all unviewed", button.text)
        view.shown.mainPane.toggleViewed(shown.first())
        assertEquals("A single mark updates the button", "Mark all viewed", button.text)
        button.doClick()
        button.doClick()
        assertTrue(viewed.isEmpty())
    }

    fun testVMarksTheFileUnderThePointerElseTheOneInView() {
        val panel = view().shown
        panel.keys.alwaysEnabled = true
        val main = panel.mainPane.sectionPaths().single()
        val related = panel.relatedPane.fileInView()!!

        fun press() = panel.actionMap.get("moves-document-viewed").actionPerformed(ActionEvent(panel, 0, null))
        press()
        assertEquals(setOf(main), viewed)
        paintOnce(panel.relatedPane)
        val area = panel.relatedPane.viewedSwitchArea(related)!!
        val at = MouseEvent(panel.relatedPane, MouseEvent.MOUSE_MOVED, 0, 0, area.centerX.toInt(), area.centerY.toInt(), 0, false)
        panel.relatedPane.dispatchEvent(at)
        assertEquals("Mark this file as viewed (V)", panel.relatedPane.getToolTipText(at))
        press()
        assertEquals(setOf(main, related), viewed)
        assertEquals("Mark this file as unviewed (V)", panel.relatedPane.getToolTipText(at))
        press()
        assertEquals(setOf(main), viewed)
    }

    fun testAFileWithoutADiffCannotBeMarkedAsViewed() {
        val files = movesDocumentFiles()
        val format = "app/orders/OrderFormat.kt"
        val panel = view(files.filter { it.path != format }, codeMoves(files)).shown
        panel.align(3, null, null)
        paintOnce(panel.relatedPane)
        assertNotNull(panel.relatedPane.linkArea(format))
        assertNull(panel.relatedPane.viewedSwitchArea(format))
        panel.relatedPane.toggleViewed(format)
        assertTrue(viewed.isEmpty())
    }

    fun testHeadersOpenDiffsAndGiveContext() {
        val panel = view().shown
        paintOnce(panel.relatedPane)
        val path = panel.relatedPane.fileInView()!!
        val link = panel.relatedPane.linkArea(path)!!
        clickAt(panel.relatedPane, Point2D.Double(link.centerX, link.centerY))
        assertEquals(listOf(path), opened)

        fun popup(
            component: Component,
            x: Double,
            y: Double,
        ) = component.dispatchEvent(
            MouseEvent(component, MouseEvent.MOUSE_PRESSED, 0, 0, x.toInt(), y.toInt(), 1, true, MouseEvent.BUTTON3),
        )
        popup(panel.relatedPane, link.centerX, link.centerY)
        assertEquals(MoveContext.File(path), contexts.removeLast())
        val row = panel.top(0, MoveSide.MAIN) + 5
        val move = panel.items[0].block.let { MoveContext.Move(MoveSelection(it.from, it.to), it) }
        popup(panel.mainPane, 200.0, row)
        assertEquals(move, contexts.removeLast())
        popup(panel.gutter, 5.0, row)
        assertEquals(move, contexts.removeLast())
        assertEquals("The keyboard acts on the selected move", move, panel.mainPane.keyTarget()?.first)
    }

    fun testABandedRowHasTheSameColorOnBothSides() {
        val panel = view().shown

        fun pixel(
            pane: MovesDocumentPane,
            index: Int,
        ): Int {
            val image = BufferedImage(pane.width, pane.height, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            pane.paint(g)
            g.dispose()
            // Inside the first row, right of its text and inside its section.
            return image.getRGB(
                pane.width - JBUI.scale(20),
                pane
                    .endOf(index, pane.camera)!!
                    .span.top
                    .toInt() + 3,
            )
        }
        // The first move is removed on the left and added on the right; it is selected, the second is not.
        for (index in listOf(0, 1)) {
            panel.align(index, null, null)
            for (shown in listOf(index, 1 - index)) {
                panel.align(shown, null, null)
                val source = pixel(panel.mainPane, shown)
                assertEquals("Move $shown", source, pixel(panel.relatedPane, shown))
                assertNotEquals(
                    EditorColorsManager
                        .getInstance()
                        .globalScheme.defaultBackground.rgb,
                    source,
                )
            }
        }
    }

    fun testContextIsAboutTheClickedBlock() {
        val files = movesDocumentFiles()
        val moves = codeMoves(files)
        val panel = view(files, moves).shown
        val shared = panel.items.filter { it.block.to == "app/orders/OrderValidator.kt" }
        assertEquals("Several blocks between the same files", 3, shared.size)
        panel.mainPane.zoomTo(0.25)
        for (item in shared) {
            for (component in listOf<Component>(panel.mainPane, panel.gutter)) {
                val y = panel.top(item.index, MoveSide.MAIN) + 2
                component.dispatchEvent(
                    MouseEvent(
                        component,
                        MouseEvent.MOUSE_PRESSED,
                        0,
                        0,
                        if (component ===
                            panel.gutter
                        ) {
                            3
                        } else {
                            200
                        },
                        y.toInt(),
                        1,
                        true,
                        MouseEvent.BUTTON3,
                    ),
                )
                val context = contexts.removeLast() as MoveContext.Move
                assertSame(item.block, context.block)
                assertSame(item.block, contextBlock(moves, context))
            }
        }
        val line = MoveContext.Move(MoveSelection("app/orders/OrderService.kt", "app/orders/OrderValidator.kt"))
        assertEquals("A line of the chart stands for the largest", shared.maxBy { it.block.lines }.block, contextBlock(moves, line))
    }

    fun testControlsWrapInANarrowView() {
        val view = view()

        fun row() = view.named<JComponent>("moves-document-controls")
        val wide = row().height
        view.setSize(520, 700)
        layOut(view)
        assertTrue("Wrapped onto more lines", row().height > wide * 3 / 2)
        for (control in row().components.filter { it.isVisible }) {
            assertTrue(control.toString(), control.x >= 0 && control.x + control.width <= row().width)
            assertTrue(control.toString(), control.y + control.height <= row().height)
        }
    }

    fun testAFontChangeKeepsTheReadersPlace() {
        val view = view()
        view.shown.align(2, null, null)
        val scheme = EditorColorsManager.getInstance().globalScheme
        val size = scheme.editorFontSize
        val old = view.shown
        val top = old.top(2, MoveSide.MAIN)
        val height = old.screenSpan(2, MoveSide.MAIN).height
        try {
            scheme.editorFontSize = size + 8
            view.updateUI()
            layOut(view)
            assertNotSame(old, view.shown)
            assertTrue("Rows grew", view.shown.screenSpan(2, MoveSide.MAIN).height > height)
            assertEquals(2, view.shown.selectedIndex())
            assertEquals(top, view.shown.top(2, MoveSide.MAIN), 1.0)
            assertEquals(top, view.shown.top(2, MoveSide.RELATED), 1.0)
        } finally {
            scheme.editorFontSize = size
        }
    }

    fun testKeysStepThroughMovesAndGoBack() {
        val panel = view().shown
        panel.keys.alwaysEnabled = true

        fun press(stroke: String) {
            val key = panel.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(stroke))
            val action = panel.actionMap.get(key)
            assertTrue(stroke, action.isEnabled)
            action.actionPerformed(ActionEvent(panel, ActionEvent.ACTION_PERFORMED, stroke))
        }
        press("N")
        press("N")
        assertAligned(panel, 2)
        press("P")
        assertAligned(panel, 1)
        press("TAB")
        assertAligned(panel, 2)
        press("shift TAB")
        assertAligned(panel, 1)
        val tab = AWTKeyStroke.getAWTKeyStroke("TAB")
        for (pane in listOf(panel.mainPane, panel.relatedPane)) {
            assertFalse(tab in pane.getFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS))
        }
        press("ESCAPE")
        assertAligned(panel, 2)
        press("ENTER")
        assertAligned(panel, 1)
        press("F4")
        assertEquals(listOf("app/orders/OrderService.kt"), opened)
        val description = panel.mainPane.accessibleContext.accessibleDescription
        assertTrue(description, description.startsWith("Outgoing · OrderService.kt 77–100 → OrderValidator.kt 217–240"))
    }

    private fun point(
        canvas: Component,
        x: Double,
        y: Double,
    ) = canvas.dispatchEvent(MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0, 0, x.toInt(), y.toInt(), 0, false))

    fun testRestingOnAMoveHighlightsItEverywhere() {
        val panel = view().shown
        val y = panel.top(0, MoveSide.MAIN) + 5
        point(panel.gutter, 5.0, y)
        assertEquals("Not at once", MoveEmphasis.IDLE, panel.emphasis(1))
        assertTrue(panel.hover.isPending)
        panel.hover.settle()
        assertEquals(MoveEmphasis.ACTIVE, panel.emphasis(0))
        assertEquals(MoveEmphasis.DIMMED, panel.emphasis(1))
        assertEquals(MoveEmphasis.DIMMED.strength, panel.strength(1))
        val tooltip = panel.gutter.getToolTipText(MouseEvent(panel.gutter, MouseEvent.MOUSE_MOVED, 0, 0, 5, y.toInt(), 0, false))
        assertTrue(tooltip, tooltip!!.startsWith("Outgoing · OrderService.kt 1–") && tooltip.endsWith(" lines"))
        panel.gutter.dispatchEvent(MouseEvent(panel.gutter, MouseEvent.MOUSE_EXITED, 0, 0, -1, -1, 0, false))
        assertEquals("Still lit on the way to another part of the move", MoveEmphasis.ACTIVE, panel.emphasis(0))
        point(panel.mainPane, 200.0, y)
        assertFalse("Back on it", panel.hover.isPending)
        panel.mainPane.dispatchEvent(MouseEvent(panel.mainPane, MouseEvent.MOUSE_EXITED, 0, 0, -1, -1, 0, false))
        panel.hover.settle()
        assertEquals(MoveEmphasis.IDLE, panel.emphasis(1))
    }

    fun testScrollingNeverHighlights() {
        val panel = view().shown
        panel.align(1, null, null)
        val y = panel.top(1, MoveSide.MAIN) + 5
        point(panel.mainPane, 200.0, y)
        wheel(panel.mainPane, 1)
        assertFalse("Scrolling drops what was about to light up", panel.hover.isPending)
        assertNull(panel.hover.lit)

        point(panel.mainPane, 201.0, panel.top(1, MoveSide.MAIN) + 30)
        panel.hover.settle()
        assertEquals(1, panel.hover.lit)
        wheel(panel.mainPane, 1)
        assertEquals("Lit while scrolling", 1, panel.hover.lit)
        panel.hover.settle()
        assertEquals("Still under the pointer", 1, panel.hover.lit)
        repeat(10) { wheel(panel.mainPane, 10) }
        panel.hover.settle()
        assertNull("Scrolled away", panel.hover.lit)

        point(panel.mainPane, 200.0, 300.0)
        panel.step(1)
        assertNull(panel.hover.lit)
        assertFalse("A chosen move is not outshone by the pointer", panel.hover.isPending)
    }

    fun testStartingAFlightDropsAPendingHighlight() {
        val previous = UiMotion.reducedMotionOverride
        val panel = view().shown
        try {
            point(panel.mainPane, 200.0, panel.top(0, MoveSide.MAIN) + 5)
            assertTrue(panel.hover.isPending)
            UiMotion.reducedMotionOverride = false
            panel.mainPane.animated = true
            panel.relatedPane.animated = true
            panel.moveToEnd(MoveSide.MAIN, last = true)
            assertTrue(panel.isFlying)
            assertFalse(panel.hover.isPending)
            assertNull(panel.hover.lit)
        } finally {
            UiMotion.reducedMotionOverride = previous
        }
    }

    fun testCrowdedLinksKeepTheArrowheadsOfTheMostImportantMoves() {
        val short = "val taxRate = loadTaxRate(region)\nval taxFloor = minimumTax(region)\nval taxNote = describeTax(region)\n"
        val long =
            "check(cart.isOpen())\ncart.lock(owner, timeout)\ncart.items.forEach(::reserve)\ncart.publish(CartReserved(owner))\n"
        val longer =
            "logger.info(\"Shipping started\")\nqueue += parcel.label()\ncourier.notify(parcel.address)\n" +
                "parcel.status = Status.SENT\narchive.store(parcel.history)\n"
        val files =
            listOf(
                movesFile("A.kt", listOf('-' to long, '-' to longer, '-' to short)),
                movesFile("B.kt", listOf('+' to longer, '+' to long, '+' to short)),
            )
        val panel = view(files).shown
        while (panel.canGoBack()) panel.goBack()
        panel.mainPane.zoomTo(0.1)
        assertNull(panel.selectedIndex())
        assertEquals(3, panel.items.size)
        val item = panel.items.minBy { it.block.lines }
        val longest = panel.items.maxBy { it.block.lines }
        assertTrue("The longest move comes first", longest.index in panel.gutter.arrowheadAreas())
        assertMarksApart(panel)
        assertEquals("Pills are for verdicts only", emptyMap<Int, Any>(), panel.gutter.badgeAreas())

        checks[item.block.selection] = MoveCheck.Done(mapOf(item.block to MoveVerdict(0.87, 0.9)), 1)
        assertEquals(
            "87%",
            panel.gutter
                .badgeAreas()[item.index]
                ?.first,
        )
    }

    fun testVerifyingShowsVerdictsOnTheLinksAndInTheBar() {
        val view = view()
        val panel = view.shown
        val button = view.named<AbstractButton>("moves-document-verify")
        val verdict = view.named<JLabel>("moves-document-verdict")
        val validator = MoveSelection("app/orders/OrderService.kt", "app/orders/OrderValidator.kt")
        val format = MoveSelection("app/orders/OrderService.kt", "app/orders/OrderFormat.kt")
        assertEquals("Verify moves", button.text)
        assertFalse(verdict.isVisible)
        assertEquals(emptyMap<Int, Any>(), panel.gutter.badgeAreas())
        button.doClick()
        assertEquals(setOf(validator, format), asked.single().toSet())

        checks[validator] = MoveCheck.Checking
        assertEquals("Verifying…", button.text)
        button.doClick()
        assertEquals("Already asked", 1, asked.size)

        val blocks = panel.items.map { it.block }.filter { it.to == validator.target }
        checks[validator] =
            MoveCheck.Done(
                mapOf(
                    blocks[0] to MoveVerdict(0.87, 0.9),
                    blocks[1] to MoveVerdict(0.12, 0.9),
                    blocks[2] to MoveVerdict(0.95, 0.9),
                ),
                3,
            )
        checks[format] = MoveCheck.Failed("No connection")
        assertEquals("Likely moved · 87%", verdict.text)
        assertEquals(
            "87%",
            panel.gutter
                .badgeAreas()
                .getValue(0)
                .first,
        )
        assertTrue(panel.describe(1).endsWith("Likely not a move · 12%"))
        assertEquals("Retry", button.text)
        button.doClick()
        assertEquals("Only what failed", listOf(format), asked.last())
        panel.step(1)
        assertEquals("Likely not a move · 12%", verdict.text)
        panel.align(3, null, null)
        assertEquals("Couldn't verify", verdict.text)
        assertEquals("No connection", verdict.toolTipText)

        checks[format] = MoveCheck.Done(mapOf(panel.items[3].block to MoveVerdict(1.0, 0.9)), 1)
        assertEquals("Check again", button.text)
        panel.mainPane.zoomTo(0.25)
        val areas = panel.gutter.badgeAreas()
        assertEquals("Every link has its verdict, also where links cross", (0..3).toSet(), areas.keys)
        assertMarksApart(panel)
        layOut(view)
        val image = BufferedImage(view.width, view.height, BufferedImage.TYPE_INT_ARGB)
        view.paint(image.createGraphics())
        val (move, badge) = areas.entries.first { it.key != panel.selectedIndex() }
        clickAt(panel.gutter, Point2D.Double(badge.second.centerX, badge.second.centerY))
        assertEquals("A badge leads to its move", move, panel.selectedIndex())

        checks.clear()
        assertEquals(emptyMap<Int, Any>(), panel.gutter.badgeAreas())
        assertEquals("Verify moves", button.text)
    }

    fun testALinkHasOneArrowheadThatAvoidsChips() {
        val panel = view().shown
        val gutter = panel.gutter
        val width = gutter.width.toDouble()
        panel.align(0, null, null)
        val (pointsRight, arriving) = gutter.arrowheadAreas().getValue(0)
        assertTrue(pointsRight)
        assertTrue("At the end the code went to", arriving.minX > width / 2)
        assertMarksApart(panel)

        // Where the code went is scrolled out of view, so a chip stands there.
        panel.setScrollTogether(false)
        panel.moveToEnd(MoveSide.RELATED, last = true)
        assertTrue(gutter.chipAreas().any { (chip, _) -> chip.side == MoveSide.RELATED && 0 in chip.blocks })
        val (stillPointsRight, leaving) = gutter.arrowheadAreas().getValue(0)
        assertTrue("It points the same way", stillPointsRight)
        assertTrue("At the end still in view", leaving.maxX < width / 2)
        assertMarksApart(panel)

        for ((selection, blocks) in panel.items.map { it.block }.groupBy { it.selection }) {
            checks[selection] = MoveCheck.Done(blocks.associateWith { MoveVerdict(0.87, 0.9) }, blocks.size)
        }
        assertTrue(gutter.badgeAreas().isNotEmpty())
        assertMarksApart(panel)
    }

    /** No arrowhead, pill or chip in the gutter covers another. */
    private fun assertMarksApart(panel: MovesDocumentPanel) {
        val gutter = panel.gutter
        val marks =
            gutter.arrowheadAreas().map { (move, head) -> "arrowhead $move" to head.second } +
                gutter.badgeAreas().map { (move, badge) -> "pill $move" to badge.second } +
                gutter.chipAreas().map { (chip, area) -> "chip ${chip.blocks}" to area }
        for ((at, mark) in marks.withIndex()) {
            for (other in marks.drop(at + 1)) {
                assertFalse("${mark.first} covers ${other.first}", mark.second.intersects(other.second.bounds2D))
            }
        }
    }

    fun testStatesWithoutMoves() {
        val files = movesDocumentFiles()
        val moves = codeMoves(files)
        val view = view(files, null)
        view.named<JLabel>("moves-document-loading")
        view.show(files, CodeMoves(emptyList()))
        view.named<JLabel>("moves-document-empty")
        view.show(files, moves)
        layOut(view)
        view.shown.align(1, null, null)
        val place = state.cameras
        viewed += files.map { it.path }
        view.named<JCheckBox>("moves-document-only-unviewed").doClick()
        view.named<JLabel>("moves-document-empty-unviewed")
        view.named<JCheckBox>("moves-document-only-unviewed").doClick()
        layOut(view)
        assertEquals("The place survives the filter", place, state.cameras)
        assertEquals(1, view.shown.selectedIndex())

        val missing = view(files.filter { it.path != "app/orders/OrderFormat.kt" }, moves).shown
        assertEquals(2, missing.relatedPane.sectionPaths().size)
        missing.align(3, null, null)
        assertAligned(missing, 3)
    }

    fun testTwoFilesExchangeCodeAtTheSameLineNumbers() {
        val first = body("calculateTax", 13)
        val second = body("calculateFee", 17)
        val files =
            listOf(
                movesFile("A.kt", listOf('-' to first, '+' to second)),
                movesFile("B.kt", listOf('-' to second, '+' to first)),
            )
        val view = view(files)
        view.focusFile("B.kt")
        layOut(view)
        val panel = view.shown
        assertEquals(listOf("B.kt"), panel.mainPane.sectionPaths())
        assertEquals(listOf("A.kt"), panel.relatedPane.sectionPaths())
        assertTrue(SwingUtilities.convertPoint(panel.mainPane, 0, 0, panel).x < panel.gutter.x)
        assertTrue(SwingUtilities.convertPoint(panel.relatedPane, 0, 0, panel).x > panel.gutter.x)
        assertEquals(listOf(false, true), panel.items.map { it.incoming })
        assertNotEquals(panel.items[0].color, panel.items[1].color)
        assertTrue(panel.top(0, MoveSide.MAIN) < panel.top(1, MoveSide.MAIN))
        assertTrue(panel.top(0, MoveSide.RELATED) > panel.top(1, MoveSide.RELATED))
        for (item in panel.items) {
            panel.align(item.index, null, null)
            assertAligned(panel, item.index)
            assertEquals(
                !item.incoming,
                panel.gutter
                    .arrowheadAreas()
                    .getValue(item.index)
                    .first,
            )
        }
        view.named<AbstractButton>("moves-document-verify").doClick()
        assertEquals(setOf(MoveSelection("A.kt", "B.kt"), MoveSelection("B.kt", "A.kt")), asked.single().toSet())
    }

    fun testFocusingAFileShowsAllItsMoves() {
        val service = "app/orders/OrderService.kt"
        val validator = "app/orders/OrderValidator.kt"
        val format = "app/orders/OrderFormat.kt"
        val files = movesDocumentFiles() + movesFile("Other.kt", listOf('-' to "val a = 1\n", '+' to "val a = 2\n"))
        val moves = codeMoves(files)
        val view = view(files, null)
        view.focusFile(validator)
        view.named<JLabel>("moves-document-loading")
        view.show(files, moves)
        layOut(view)
        assertEquals("A file that is both stays on the left", validator, state.mainPath)
        assertAligned(view.shown, 0)

        // The new file only receives code, so both contributors are shown.
        view.focusFile(format)
        layOut(view)
        assertEquals(format, state.mainPath)
        assertEquals(listOf(format), view.shown.mainPane.sectionPaths())
        assertEquals(
            setOf(service, validator),
            view.shown.relatedPane
                .sectionPaths()
                .toSet(),
        )
        assertTrue(view.shown.items.all { it.incoming })
        assertAligned(view.shown, 0)

        view.focusFile("Other.kt")
        assertNull(view.panel)
        assertEquals("No moves found for Other.kt.", view.named<JLabel>("moves-document-empty-file").text)
        val previous = state.mainPath!!
        val choice = view.named<PillComboBox<DocumentFile>>("moves-document-file")
        assertNull(choice.selectedItem)
        choice.selectedIndex = (0 until choice.itemCount).single { choice.getItemAt(it).path == previous }
        assertEquals("The file shown before can be chosen again", previous, view.shown.let { state.mainPath })

        view.focusFile("Other.kt")
        view.focusFile(null)
        assertEquals(previous, state.mainPath)
        assertNotNull(view.panel)

        view.focusFile("Other.kt")
        view.show(files, CodeMoves(emptyList()))
        assertEquals("No moves found for Other.kt.", view.named<JLabel>("moves-document-empty-file").text)

        onlyUnviewed = true
        viewed += service
        viewed += validator
        view.show(files, moves)
        view.focusFile(service)
        assertEquals("No unviewed moves for $service.", view.named<JLabel>("moves-document-empty-file").text)
        viewed.clear()
        view.show(files, moves)
        layOut(view)
        assertEquals("Shown once its moves are", service, state.mainPath)
        assertNotNull(view.panel)
    }

    fun testFocusingAMoveOpensItsSourceAtTheMove() {
        val files = movesDocumentFiles()
        val moves = codeMoves(files)
        val firstMove = moves.blocks.first()
        val lastMove = moves.blocks.last()
        val view = view(files, null)

        fun assertShows(block: MovedBlock) {
            layOut(view)
            assertEquals(block.from, state.mainPath)
            val index = view.shown.selectedIndex()!!
            assertEquals(block, view.shown.items[index].block)
            assertAligned(view.shown, index)
        }

        // Asked for before the moves are found, as when the page opens for the first time.
        view.focusMove(lastMove)
        view.show(files, moves)
        assertShows(lastMove)

        view.focusFile("Other.kt")
        view.focusMove(firstMove)
        assertShows(firstMove)
    }

    fun testHundredsOfMovesInLongFiles() {
        val blocks = (1..300).map { n -> n to body("task$n", n) }

        fun block(
            n: Int,
            to: String,
            toLine: Int,
        ) = ((n - 1) * 7 + 2).let { MovedBlock("Big.kt", to, it..it + 5, toLine..toLine + 5, 4) }
        val even = (2..300 step 2).map { block(it, "Even.kt", (it / 2 - 1) * 6 + 1) }
        val odd = (1..299 step 2).map { block(it, "Odd.kt", (299 - it) / 2 * 7 + 2) }
        val moves = CodeMoves(listOf(FileMoves("Big.kt", 1500, 1200, listOf(MoveTarget("Even.kt", even), MoveTarget("Odd.kt", odd)))))
        val files =
            listOf(
                movesFile("Big.kt", blocks.flatMap { (n, text) -> listOf(' ' to "val keep$n = $n\n", '-' to text) }),
                movesFile("Even.kt", blocks.filter { it.first % 2 == 0 }.map { '+' to it.second }),
                movesFile(
                    "Odd.kt",
                    blocks.filter { it.first % 2 == 1 }.reversed().flatMap { (n, text) -> listOf(' ' to "val odd$n = 1\n", '+' to text) },
                ),
            )
        val panel = view(files, moves).shown
        assertEquals(300, panel.items.size)
        for (index in listOf(0, 1, 150, 298, 299)) {
            panel.align(index, null, null)
            assertAligned(panel, index)
            val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_ARGB)
            panel.paint(image.createGraphics())
        }
        panel.mainPane.zoomTo(0.25)
        assertTrue(panel.gutter.chipAreas().any { it.first.collapsed })
        val areas = panel.gutter.chipAreas().map { it.second }
        assertTrue(areas.all { a -> areas.none { b -> a !== b && a.intersects(b) } })
    }
}

/** A file from its parts: kept (' '), removed ('-') and added ('+') text. */
internal fun movesFile(
    path: String,
    parts: List<Pair<Char, String>>,
    previousPath: String? = null,
): ReviewFile {
    val before = parts.filter { it.first != '+' }.joinToString("") { it.second }
    val after = parts.filter { it.first != '-' }.joinToString("") { it.second }
    val changes = mutableListOf<LineChange>()
    var old = 0
    var new = 0
    for ((kind, text) in parts) {
        val lines = text.count { it == '\n' }
        when (kind) {
            '-' -> changes += LineChange(old, old + lines, new, new).also { old += lines }
            '+' -> changes += LineChange(old, old, new, new + lines).also { new += lines }
            else -> {
                old += lines
                new += lines
            }
        }
    }
    val status =
        when {
            previousPath != null -> "renamed"
            before.isEmpty() -> "added"
            else -> "modified"
        }
    return ReviewFile(path, "/$path", previousPath, status, reviewPatch(before, after, changes), path, before, after)
}

private fun body(
    name: String,
    seed: Int,
): String =
    "fun $name(order: Order): Int {\n    val subtotal$seed = order.items.sumOf { it.price * $seed }\n" +
        "    val discount$seed = order.customer.discountFor(subtotal$seed)\n\n    return subtotal$seed - discount$seed\n}\n"

/**
 * A renamed service whose first function moved to the end of a validator, two from its middle to the validator and a new
 * file, and its last to the start of that new file; the validator lost a function to the new file too.
 */
internal fun movesDocumentFiles(): List<ReviewFile> {
    fun filler(name: String): String {
        val compute = "compute${name.replaceFirstChar(Char::uppercase)}"
        return (1..70).joinToString("") { "val $name$it = $compute($it, retries = ${it % 5})\n" }
    }

    fun long(name: String) =
        "fun $name(order: Order): Report {\n" +
            (1..22).joinToString("") { "    val $name$it = order.lines[$it].amount.toMoney(\"$name\")\n" } +
            "    return Report($name)\n}\n"
    val first = body("validateOrder", 3)
    val middle = long("summarize")
    val second = body("applyDiscount", 5)
    val end = body("formatTotal", 7)
    val own = body("checkAddress", 11)
    return listOf(
        movesFile(
            "app/orders/OrderService.kt",
            listOf(
                '-' to first,
                ' ' to filler("alpha"),
                '-' to middle,
                ' ' to filler("beta"),
                '-' to second,
                ' ' to filler("gamma") + filler("delta"),
                '-' to end,
            ),
            previousPath = "app/OrderService.kt",
        ),
        movesFile(
            "app/orders/OrderValidator.kt",
            listOf(
                '-' to own,
                ' ' to filler("rule"),
                '+' to second,
                ' ' to filler("check") + filler("test"),
                '+' to middle + "\n" + first,
            ),
        ),
        movesFile("app/orders/OrderFormat.kt", listOf('+' to end + "\n" + filler("style") + own)),
    )
}
