package dev.insight.review.ui

import com.intellij.testFramework.ApplicationRule
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.codereview.CodeFile
import dev.insight.codereview.DeepTopicsZoom
import dev.insight.diff.DiffReviewState
import dev.insight.diff.ReviewComparison
import dev.insight.diff.ReviewDiffMode
import dev.insight.diff.ReviewDiffRequest
import dev.insight.diff.ReviewFile
import dev.insight.diff.ReviewSnapshot
import dev.insight.review.AtomGrouping
import dev.insight.review.AtomScope
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.ReviewedFiles
import dev.insight.review.Summary
import dev.insight.review.SummaryKind
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.asGrouping
import dev.insight.review.atoms.AtomDeclaration
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomSourceFile
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.diffAtoms
import dev.insight.review.atoms.sourceAtoms
import dev.insight.review.buildSummaryTree
import dev.insight.review.buildTopicSummaryTree
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class AtomsPanelTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @Test
    fun `opening the Atoms card does not read source text on the EDT`() {
        val files =
            List(12) { index ->
                val file = CodeFile("F$index.kt", "/repo/F$index.kt", "val n = $index")
                object : ReviewSource by file {
                    override val textNeedsMaterialization = true
                    override val text: String
                        get() {
                            check(!SwingUtilities.isEventDispatchThread()) { "Read $path on the EDT" }
                            return file.text
                        }
                }
            }
        SwingUtilities.invokeAndWait {
            val card = AtomsCanvasCard(ReviewVocabulary.CODE, null, { AtomsCanvasActions() }) {}
            try {
                card.card(AtomsContent(files, null, ReviewTopics(files)))
            } finally {
                card.dispose()
            }
        }
    }

    private val patchA =
        listOf(
            "@@ -1,3 +1,4 @@ fun parse",
            " a",
            "-b",
            "+c",
            "+d",
            " e",
            "@@ -20,2 +21,2 @@ fun close",
            "-y",
            "+z",
        ).joinToString("\n", postfix = "\n")
    private val patchB = "@@ -5,1 +5,1 @@ fun write\n-old\n+new\n"
    private val fileA = ReviewFile("src/Parser.kt", "/repo/src/Parser.kt", null, "modified", patchA, "a1")
    private val fileB = ReviewFile("src/Writer.kt", "/repo/src/Writer.kt", null, "modified", patchB, "b1")
    private val files = listOf(fileA, fileB)

    private val units = diffAtoms(files).map { AtomUnit.of(listOf(it)) }
    private val parse = units.first { it.path == fileA.path && it.rows.first == 1 }
    private val close = units.first { it.path == fileA.path && it.rows.first == 7 }
    private val write = units.single { it.path == fileB.path }

    private fun summaries(withClose: Boolean = true) =
        AtomSummaries(
            units,
            buildMap {
                put(
                    parse.id,
                    Summary(
                        listOf(
                            SummarySegment("Replaces b with c and d. ", listOf(SummarySource.Rows(3, 5))),
                            SummarySegment("This keeps parsing lenient.", emptyList()),
                        ),
                    ),
                )
                if (withClose) put(close.id, Summary(listOf(SummarySegment("Renames y to z.", listOf(SummarySource.Rows(8, 9))))))
                put(write.id, Summary(listOf(SummarySegment("Writes the new value.", listOf(SummarySource.Rows(3, 3))))))
            },
        )

    private fun panel(
        topics: ReviewTopics = ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output")),
        summaries: AtomSummaries? = summaries(),
        view: AtomsReadingState = AtomsReadingState(),
        sources: List<dev.insight.review.ReviewSource> = files,
        atomTopics: Map<String, String> = emptyMap(),
        grouping: AtomGrouping = AtomGrouping.TOPICS,
    ): AtomsPanel =
        AtomsPanel(
            AtomsContent(sources, summaries, topics, grouping, atomTopics = atomTopics),
            view,
            AtomsPanelActions(),
            memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
        ).apply {
            animated = false
            setSize(2600, 1400)
            paintOnce(this)
        }

    @Test
    fun `a long page creates checkboxes only for the files near the screen`() {
        val many =
            List(40) { ReviewFile("src/F$it.kt", "/repo/src/F$it.kt", null, "modified", "@@ -1,1 +1,1 @@ fun f$it\n-a\n+b\n", "h$it") }
        val manyUnits = diffAtoms(many).map { AtomUnit.of(listOf(it)) }
        val manySummaries =
            AtomSummaries(manyUnits, manyUnits.associate { it.id to Summary(listOf(SummarySegment("Changes ${it.path}.", emptyList()))) })

        fun build(cameraY: Double) =
            AtomsPanel(
                AtomsContent(many, manySummaries, ReviewTopics(many, many.associate { it.path to "Core > All" })),
                AtomsReadingState(),
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, cameraY) },
            ).apply {
                animated = false
                setSize(1200, 300)
                paintOnce(this)
            }

        val first = many.first().path
        val last = many.last().path
        val top = build(0.0)
        val lastTop =
            try {
                assertTrue(top.wall(first)!!.marks.componentCount > 0)
                assertEquals(0, top.wall(last)!!.marks.componentCount)
                assertTrue(
                    top
                        .wall(first)!!
                        .blocks
                        .flatMap { it.items }
                        .all { it.textCreated },
                )
                assertTrue(
                    top
                        .wall(last)!!
                        .blocks
                        .flatMap { it.items }
                        .none { it.textCreated },
                )
                top.sectionBodyTop(index(top, last))!!.toDouble()
            } finally {
                top.dispose()
            }

        val bottom = build(lastTop - 10)
        try {
            assertTrue(bottom.wall(last)!!.marks.componentCount > 0)
            assertEquals(0, bottom.wall(first)!!.marks.componentCount)
        } finally {
            bottom.dispose()
        }
    }

    @Test fun `atom topic cards stand beside exactly their atoms' blocks`() {
        val panel =
            panel(
                grouping = AtomGrouping.ATOM_TOPICS,
                atomTopics =
                    mapOf(
                        parse.key to "Core > Syntax > Grammar",
                        close.key to "Core > Lifecycle",
                        write.key to "Core > Syntax > Output",
                    ),
            )
        try {
            // Files keep their file topic order: Writer (Core > Output) before Parser (Core > Parsing).
            assertEquals(listOf(fileB.path, fileA.path), panel.outline.files.map { it.path })
            val a = index(panel, fileA.path)
            val b = index(panel, fileB.path)

            fun edges(
                section: Int,
                unit: AtomUnit,
            ): Pair<Int, Int> {
                val block = (panel.sectionView(section) as AtomWallBody).blocks.single { it.entry.unit.id == unit.id }
                val top = panel.sectionBodyTop(section)!!
                return top + block.top to top + block.bottom
            }

            fun card(key: String): Pair<Int, Int> = panel.railCardBounds(key)!!.let { it.y to it.y + it.height }
            val writeKey = "${fileB.path}#${write.id}"
            val parseKey = "${fileA.path}#${parse.id}"
            val closeKey = "${fileA.path}#${close.id}"
            assertEquals(
                listOf("atom:0:$writeKey", "atom:1:$writeKey", "atom:2:$writeKey", "atom:2:$parseKey", "atom:1:$closeKey"),
                panel.railKeys,
            )
            // One top-level card runs from Writer's hunk to Parser's last hunk; Syntax covers Writer's hunk and Parser's first.
            assertEquals(edges(b, write).first to edges(a, close).second, card("atom:0:$writeKey"))
            assertEquals(edges(b, write).first to edges(a, parse).second, card("atom:1:$writeKey"))
            assertEquals(edges(b, write), card("atom:2:$writeKey"))
            assertEquals(edges(a, parse), card("atom:2:$parseKey"))
            assertEquals(edges(a, close), card("atom:1:$closeKey"))
            // A card beside one hunk is shorter than its file's section.
            assertTrue(panel.railCardBounds("atom:1:$closeKey")!!.height < panel.sectionBounds(a)!!.height)
        } finally {
            panel.dispose()
        }
    }

    private fun index(
        panel: AtomsPanel,
        path: String,
    ) = (0 until panel.sectionCount).first { panel.sectionPath(it) == path }

    /** Where sentence [segment] of [unit] is on screen, a little into its text; a null segment points at the unit's heading. */
    private fun sentence(
        panel: AtomsPanel,
        unit: AtomUnit,
        segment: Int?,
        checkbox: Boolean = false,
    ): Point2D {
        val index = index(panel, unit.path)
        val section = panel.sectionBounds(index)!!
        val wall = panel.wall(unit.path)!!
        val block = wall.blocks.first { it.entry.unit.id == unit.id }
        val x = if (checkbox) JBUI.scale(AtomWallBody.PAD) + 2.0 else wall.textLeft + 4.0
        val point =
            if (segment == null) {
                Point2D.Double(x, block.top + 2.0)
            } else {
                val item = block.items.first { it.segment == segment }
                Point2D.Double(x, (item.top + item.bottom) / 2.0)
            }
        return panel.screenOf(Point2D.Double(section.x + 1 + point.x, panel.sectionBodyTop(index)!! + point.y))
    }

    private fun shownPatches(panel: AtomsPanel) = allDescendants(panel.shownNote()!!).filterIsInstance<PatchView>()

    private fun hoverAt(
        panel: AtomsPanel,
        at: Point2D,
    ) {
        movePointer(panel, at)
        panel.finishHoverDelay()
    }

    @Test
    fun `partial marks survive scope and ref updates but reset when the comparison request changes`() {
        val state = DiffReviewState()
        val snapshot = ReviewSnapshot(files, emptyList())
        state.update(snapshot)
        val view = AtomViewedState()
        val entries = AtomDocument(summaries()).file(fileA.path)!!.entries
        val first = view.forFile(fileA, state.reviewed)
        assertNull(first.toggle(entries.first(), 0, entries))
        assertFalse(state.reviewed.isReviewed(fileA.path))

        view.forFile(fileB, state.reviewed)
        state.update(snapshot.copy(comparison = snapshot.comparison.copy(baseRevision = "later")))
        assertSame(first, view.forFile(fileA, state.reviewed))
        assertEquals(true, first.viewed(entries.first(), 0))

        val request = ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "main", "topic")
        state.update(snapshot.copy(comparison = ReviewComparison(request)))
        assertEquals(false, view.forFile(fileA, state.reviewed).viewed(entries.first(), 0))
    }

    @Test
    fun `keyboard and accessible actions update named checkbox states in place`() {
        val panel = panel()
        try {
            val gutter = panel.wall(fileA.path)!!.marks
            val section = index(panel, fileA.path)
            assertSame(gutter, panel.accessibleContext.getAccessibleChild(section))
            val block = gutter.accessibleContext.getAccessibleChild(0).accessibleContext
            val sentence = gutter.getComponent(1) as JCheckBox
            assertTrue(sentence.isFocusable)
            assertEquals(AccessibleRole.CHECK_BOX, sentence.accessibleContext.accessibleRole)
            assertTrue(sentence.accessibleContext.accessibleName.contains("Replaces b with c and d."))
            assertFalse(sentence.accessibleContext.accessibleStateSet.contains(AccessibleState.CHECKED))
            for (stroke in listOf("pressed SPACE", "released SPACE")) {
                val key = KeyStroke.getKeyStroke(stroke)
                val action = sentence.actionMap.get(sentence.inputMap.get(key))
                val event = KeyEvent(sentence, key.keyEventType, 0, 0, key.keyCode, ' ')
                assertTrue(SwingUtilities.notifyAction(action, key, event, sentence, 0))
            }
            assertTrue(sentence.accessibleContext.accessibleStateSet.contains(AccessibleState.CHECKED))
            assertTrue(block.accessibleStateSet.contains(AccessibleState.INDETERMINATE))
            assertTrue(block.accessibleAction.doAccessibleAction(0))
            assertTrue(block.accessibleStateSet.contains(AccessibleState.CHECKED))
            assertFalse(block.accessibleStateSet.contains(AccessibleState.INDETERMINATE))
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `sentence and block marks filter the document and reach the shared file only when unanimous`() {
        val reviewed = ReviewedFiles().apply { restore(files) }
        val content = AtomsContent(files, summaries(withClose = false), ReviewTopics(files))
        lateinit var card: AtomsCanvasCard
        lateinit var controls: JPanel
        val updates = mutableListOf<Boolean>()
        card =
            AtomsCanvasCard(
                ReviewVocabulary.DIFF,
                null,
                { AtomsCanvasActions() },
                reviewed,
                setViewed = { paths, value ->
                    assertEquals(listOf(fileA.path), paths)
                    updates += value
                    reviewed.set(paths, value)
                    card.syncReviewed()
                },
            ) { controls = card.card(content) }
        controls = card.card(content)

        fun toggle(
            unit: AtomUnit,
            segment: Int? = null,
        ) {
            val panel = card.panel!!
            panel.animated = false
            panel.setSize(2600, 1400)
            panel.zoomTo(1.0, java.awt.Point(0, 0))
            paintOnce(panel)
            val at = sentence(panel, unit, segment, checkbox = true)
            val target = SwingUtilities.getDeepestComponentAt(panel, at.x.toInt(), at.y.toInt())
            assertTrue(target is JCheckBox)
            val point = SwingUtilities.convertPoint(panel, Point(at.x.toInt(), at.y.toInt()), target)
            clickAt(target, Point2D.Double(point.x.toDouble(), point.y.toDouble()))
        }

        fun filter() = allDescendants(controls).filterIsInstance<JCheckBox>().single { it.name == "atoms-only-unviewed" }

        try {
            val original = card.panel
            toggle(parse, 0)
            assertSame(original, card.panel)
            assertTrue(updates.isEmpty())
            filter().doClick()
            assertEquals(
                listOf(1),
                card.panel!!
                    .wall(fileA.path)!!
                    .blocks
                    .first()
                    .items
                    .map { it.segment },
            )

            toggle(parse)
            assertEquals(
                listOf(close.id),
                card.panel!!
                    .wall(fileA.path)!!
                    .shownBlocks
                    .map { it.entry.unit.id },
            )
            assertTrue(updates.isEmpty())
            toggle(close)
            assertEquals(listOf(true), updates)
            assertTrue(reviewed.isReviewed(fileA.path))
            assertNull(card.panel!!.wall(fileA.path))
            assertNotNull(card.panel!!.wall(fileB.path))

            filter().doClick()
            toggle(parse, 0)
            assertTrue(reviewed.isReviewed(fileA.path))
            // An explicit whole-file mark from another view replaces the partial Atoms state.
            reviewed.set(listOf(fileA.path), true)
            card.syncReviewed()
            filter().doClick()
            assertNull(card.panel!!.wall(fileA.path))
            filter().doClick()

            toggle(parse)
            assertTrue(reviewed.isReviewed(fileA.path))
            toggle(close)
            assertEquals(listOf(true, false), updates)
            assertFalse(reviewed.isReviewed(fileA.path))
        } finally {
            card.dispose()
        }
    }

    @Test
    fun `the wall groups files by the topic rail and shows a block per unit`() {
        val panel = panel()
        assertEquals(listOf("0:core", "1:core > output", "1:core > parsing"), panel.railKeys)
        assertEquals(listOf(fileB.path, fileA.path), (0 until panel.sectionCount).map { panel.sectionPath(it) })
        assertEquals(
            listOf("${parse.id}: Replaces b with c and d.\nThis keeps parsing lenient.", "${close.id}: Renames y to z."),
            panel.wall(fileA.path)!!.describe(),
        )
    }

    @Test
    fun `sentence rows laid out from cached measurements match their text areas`() {
        val wall = panel(summaries = summaries(withClose = false)).wall(fileA.path)!!
        val items = wall.blocks.flatMap { it.items }
        assertTrue(items.isNotEmpty())
        for (item in items) {
            assertEquals(item.text.height, item.text.preferredSize.height)
            assertEquals(maxOf(item.text.preferredSize.height, wall.marks.iconHeight), item.rowHeight)
        }
    }

    @Test
    fun `block headings leave room for their checkboxes and a gap between blocks`() {
        val wall = panel().wall(fileA.path)!!
        val (first, second) = wall.blocks

        for (block in wall.blocks) {
            assertTrue(block.textTop - block.top >= wall.marks.iconHeight + JBUI.scale(2))
        }
        assertEquals(JBUI.scale(AtomWallBody.GAP), second.top - first.bottom)
        assertNull(wall.partAt(Point(wall.textLeft, first.bottom)))
    }

    @Test
    fun `summary text uses a 20 percent larger font and places each sentence on its own line`() {
        val panel = panel(summaries = summaries(withClose = false))
        val wall = panel.wall(fileA.path)!!
        val expectedSize = JBFont.label().size2D * AtomWallBody.SUMMARY_FONT_SCALE
        assertEquals(expectedSize, wall.textFont.size2D, 0.01f)

        val parseBlock = wall.blocks.first { it.entry.unit.id == parse.id }
        assertEquals(2, parseBlock.items.size)
        assertEquals("Replaces b with c and d.", parseBlock.items[0].text.text)
        assertEquals("This keeps parsing lenient.", parseBlock.items[1].text.text)
        assertTrue(parseBlock.items[1].top > parseBlock.items[0].bottom)
        assertEquals(
            expectedSize,
            parseBlock.items[0]
                .text.font.size2D,
            0.01f,
        )

        val closeBlock = wall.blocks.first { it.entry.unit.id == close.id }
        assertTrue(closeBlock.items.isEmpty())
        assertEquals(expectedSize, closeBlock.emptyText!!.font.size2D, 0.01f)

        hoverAt(panel, sentence(panel, parse, 0))
        assertEquals(parse.id to 0, wall.active)
        hoverAt(panel, sentence(panel, parse, 1))
        assertEquals(parse.id to 1, wall.active)
    }

    @Test
    fun `hovering a sentence shows only its cited rows with them highlighted`() {
        val panel = panel()
        hoverAt(panel, sentence(panel, parse, 0))
        val note = panel.shownNote()!!
        assertEquals("part:${AtomsPanel.partKey(parse, 0)}", note.name)
        val view = shownPatches(panel).single()
        assertEquals(listOf(3, 4, 5), view.highlightedRows())
        assertEquals((1..6).toList(), view.shownRows())
        assertEquals(parse.id to 0, panel.wall(fileA.path)!!.active)
    }

    @Test
    fun `a sentence citing nothing falls back to its whole unit`() {
        val panel = panel()
        hoverAt(panel, sentence(panel, parse, 1))
        assertEquals("part:${AtomsPanel.partKey(parse, 1)}", panel.shownNote()!!.name)
        assertEquals((1..6).toList(), shownPatches(panel).single().highlightedRows())
    }

    @Test
    fun `a unit without a summary yet reads as such and shows its whole unit`() {
        val panel = panel(summaries = summaries(withClose = false))
        assertTrue(panel.wall(fileA.path)!!.describe().contains("${close.id}: No summary yet"))
        hoverAt(panel, sentence(panel, close, null))
        assertEquals("part:${AtomsPanel.partKey(close, null)}", panel.shownNote()!!.name)
        val view = shownPatches(panel).single()
        assertEquals(listOf(7, 8, 9), view.highlightedRows())
        // Context stays inside the unit's own hunk.
        assertEquals(listOf(7, 8, 9), view.shownRows())
    }

    @Test
    fun `quick passes skip previews and moving onto the open preview cancels switching and hiding`() {
        SwingUtilities.invokeAndWait {
            val panel = panel()
            try {
                val first = sentence(panel, parse, 0)
                val second = sentence(panel, write, 0)
                movePointer(panel, first)
                movePointer(panel, second)
                assertNull(panel.shownNote())
                leavePointer(panel)
                panel.finishHoverDelay()
                assertNull(panel.shownNote())

                hoverAt(panel, first)
                val preview = panel.shownNote()!!
                movePointer(panel, second)
                assertSame(preview, panel.shownNote())
                enterComponent(shownPatches(panel).single())
                panel.finishHoverDelay()
                assertSame(preview, panel.shownNote())

                leavePointer(panel)
                assertSame(preview, panel.shownNote())
                enterComponent(preview)
                panel.finishHoverDelay()
                assertSame(preview, panel.shownNote())

                leavePointer(panel)
                panel.finishHoverDelay()
                assertNull(panel.shownNote())
            } finally {
                panel.dispose()
            }
        }
    }

    @Test
    fun `hover previews over a pin, leaving returns to it, and back unpins first`() {
        val panel = panel()
        assertFalse(panel.hasReturnPoint)
        clickAt(panel, sentence(panel, parse, 0))
        val pinned = "part:${AtomsPanel.partKey(parse, 0)}"
        assertEquals(pinned, panel.shownNote()!!.name)
        assertTrue(panel.hasReturnPoint)
        hoverAt(panel, sentence(panel, write, 0))
        assertEquals("part:${AtomsPanel.partKey(write, 0)}", panel.shownNote()!!.name)
        assertEquals(write.id to 0, panel.wall(fileB.path)!!.active)
        assertNull(panel.wall(fileA.path)!!.active)
        leavePointer(panel)
        assertEquals("part:${AtomsPanel.partKey(write, 0)}", panel.shownNote()!!.name)
        panel.finishHoverDelay()
        assertEquals(pinned, panel.shownNote()!!.name)
        panel.back()
        assertNull(panel.shownNote())
        assertFalse(panel.hasReturnPoint)
        assertNull(panel.wall(fileA.path)!!.active)
    }

    @Test
    fun `a pinned sentence survives a rebuild with new summaries`() {
        val view = AtomsReadingState()
        val first = panel(view = view, summaries = summaries(withClose = false))
        clickAt(first, sentence(first, parse, 0))
        assertEquals(AtomsPanel.partKey(parse, 0), view.pinned)
        val second = panel(view = view)
        assertEquals("part:${AtomsPanel.partKey(parse, 0)}", second.shownNote()!!.name)
    }

    @Test
    fun `a rail card shows the full diffs of its files`() {
        val panel = panel()
        val card = panel.railCardOnScreen("0:core")!!
        hoverAt(panel, Point2D.Double(card.centerX, card.centerY))
        assertEquals("card-summary:0:core", panel.shownNote()!!.name)
        val views = shownPatches(panel)
        assertEquals(2, views.size)
        assertTrue(views.all { it.highlightedRows().isEmpty() })
    }

    @Test
    fun `a file heading shows its whole diff while the body shows only sentences`() {
        val panel = panel()
        val index = index(panel, fileA.path)
        val section = panel.sectionBounds(index)!!
        hoverAt(panel, panel.screenOf(Point2D.Double(section.x + 40.0, section.y + 4.0)))
        assertEquals("summary:${fileA.path}", panel.shownNote()!!.name)
        assertEquals((1..9).toList(), shownPatches(panel).single().shownRows())
        // Padding below the last block is part of the body, not the heading, and shows nothing of its own.
        hoverAt(panel, panel.screenOf(Point2D.Double(section.x + 40.0, section.maxY - 2.0)))
        assertNull(panel.shownNote())
    }

    @Test
    fun `without topics the files read in path order with no rail`() {
        val panel = panel(topics = ReviewTopics(files))
        assertTrue(panel.railKeys.isEmpty())
        assertEquals(listOf(fileA.path, fileB.path), (0 until panel.sectionCount).map { panel.sectionPath(it) })
    }

    @Test
    fun `sections stretch so a card over one file fits its title at the farthest zoom`() {
        val panel = panel()
        for (index in 0 until panel.sectionCount) {
            val card = panel.sectionBounds(index)!!.height * DeepTopicsZoom.MIN
            assertTrue("section $index is only $card px tall at the farthest zoom", card >= 24)
        }
    }

    @Test
    fun `a long title stretches its own section more than a short one`() {
        val long = "Request parsing and validation of incoming configuration payloads before dispatch"
        val panel = panel(topics = ReviewTopics(files, mapOf(fileA.path to long, fileB.path to "Output")))

        fun card(path: String) =
            panel.sectionBounds((0 until panel.sectionCount).single { panel.sectionPath(it) == path })!!.height * DeepTopicsZoom.MIN
        val longCard = card(fileA.path)
        val shortCard = card(fileB.path)
        assertTrue("a long title gets only $longCard px against $shortCard px", longCard > shortCard + 24)
    }

    @Test
    fun `atom topic cards stretch their blocks so every title fits at the farthest zoom`() {
        val panel =
            panel(
                grouping = AtomGrouping.ATOM_TOPICS,
                atomTopics =
                    mapOf(
                        parse.key to "Core > Syntax > Grammar",
                        close.key to "Core > Lifecycle",
                        write.key to "Core > Syntax > Output",
                    ),
            )
        try {
            for (key in panel.railKeys) {
                val cardHeight = panel.railCardBounds(key)!!.height * DeepTopicsZoom.MIN
                assertTrue("atom topic card $key is only $cardHeight px tall at the farthest zoom", cardHeight >= 24)
            }
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `a long atom topic title stretches its own block more than a short one`() {
        val long = "Request parsing and validation of incoming configuration payloads before dispatch"
        val panel =
            panel(
                grouping = AtomGrouping.ATOM_TOPICS,
                atomTopics =
                    mapOf(
                        parse.key to "Core > $long",
                        close.key to "Core > Short",
                        write.key to "Other > Output",
                    ),
            )
        try {
            fun blockHeight(
                path: String,
                unit: AtomUnit,
            ): Double {
                val block = panel.wall(path)!!.blocks.single { it.entry.unit.id == unit.id }
                return (block.bottom - block.top) * DeepTopicsZoom.MIN
            }
            val longBlock = blockHeight(fileA.path, parse)
            val shortBlock = blockHeight(fileA.path, close)
            assertTrue("a long atom topic gets only $longBlock px against $shortBlock px", longBlock > shortBlock + 24)

            val parseCard = panel.railCardBounds("atom:1:${fileA.path}#${parse.id}")!!.height * DeepTopicsZoom.MIN
            assertTrue("long atom topic card is only $parseCard px tall at the farthest zoom", parseCard >= 24)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `an atom topic card spanning across files accounts for the cross-file gap and fits at the farthest zoom`() {
        val longTop = "Cross-file configuration synchronization and verification pipeline"
        val panel =
            panel(
                grouping = AtomGrouping.ATOM_TOPICS,
                atomTopics =
                    mapOf(
                        write.key to "$longTop > Writer",
                        parse.key to "$longTop > Parser",
                        close.key to "$longTop > Cleanup",
                    ),
            )
        try {
            val topKey = panel.railKeys.first { it.startsWith("atom:0:") }
            val topCard = panel.railCardBounds(topKey)!!.height * DeepTopicsZoom.MIN
            assertTrue("cross-file atom topic card is only $topCard px tall at the farthest zoom", topCard >= 24)
            for (key in panel.railKeys) {
                val cardHeight = panel.railCardBounds(key)!!.height * DeepTopicsZoom.MIN
                assertTrue("atom topic card $key is only $cardHeight px tall at the farthest zoom", cardHeight >= 24)
            }
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `hovering atom topic cards previews only their atoms instead of whole files`() {
        val created = mutableListOf<FakeViewer>()
        val atomTopics =
            mapOf(
                write.key to "Pipeline > Writer",
                parse.key to "Pipeline > Parser",
                close.key to "Cleanup > Close",
            )
        val panel =
            AtomsPanel(
                AtomsContent(
                    files,
                    summaries(),
                    ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output")),
                    AtomGrouping.ATOM_TOPICS,
                    atomTopics = atomTopics,
                ),
                AtomsReadingState(),
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
                nativeViewers = { FakeViewer().also(created::add) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            // Same file, two different atom topic cards: Parser (rows 1..6) vs Close (rows 7..9).
            val parseKey = "atom:1:${fileA.path}#${parse.id}"
            val closeKey = "atom:1:${fileA.path}#${close.id}"
            val parseCard = panel.railCardOnScreen(parseKey)!!
            hoverAt(panel, Point2D.Double(parseCard.centerX, parseCard.centerY))
            assertEquals("card-summary:$parseKey", panel.shownNote()!!.name)
            assertEquals(listOf((1..6).toList()), shownPatches(panel).map { it.shownRows() })
            assertTrue(allDescendants(panel.shownNote()!!).none { it is FakeViewer })

            val closeCard = panel.railCardOnScreen(closeKey)!!
            hoverAt(panel, Point2D.Double(closeCard.centerX, closeCard.centerY))
            assertEquals("card-summary:$closeKey", panel.shownNote()!!.name)
            assertEquals(listOf((7..9).toList()), shownPatches(panel).map { it.shownRows() })
            assertTrue(allDescendants(panel.shownNote()!!).none { it is FakeViewer })

            // Cross-file atom topic card spanning Writer (fileB, rows 1..3) and Parser (fileA, rows 1..6).
            val pipelineKey = "atom:0:${fileB.path}#${write.id}"
            val pipelineCard = panel.railCardOnScreen(pipelineKey)!!
            hoverAt(panel, Point2D.Double(pipelineCard.centerX, pipelineCard.centerY))
            assertEquals("card-summary:$pipelineKey", panel.shownNote()!!.name)
            assertEquals(listOf((1..3).toList(), (1..6).toList()), shownPatches(panel).map { it.shownRows() })
            assertTrue(created.isEmpty())
            assertTrue(shownPatches(panel).all { it.highlightedRows().isEmpty() })
        } finally {
            panel.dispose()
        }

        // File-level Topics cards still use the native viewer.
        val fileCreated = mutableListOf<FakeViewer>()
        val fileTopicsPanel =
            AtomsPanel(
                AtomsContent(
                    files,
                    summaries(),
                    ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output")),
                    AtomGrouping.TOPICS,
                ),
                AtomsReadingState(),
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
                nativeViewers = { FakeViewer().also(fileCreated::add) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            val coreCard = fileTopicsPanel.railCardOnScreen("0:core")!!
            hoverAt(fileTopicsPanel, Point2D.Double(coreCard.centerX, coreCard.centerY))
            assertEquals("card-summary:0:core", fileTopicsPanel.shownNote()!!.name)
            assertEquals(2, fileCreated.size)
            assertEquals(2, allDescendants(fileTopicsPanel.shownNote()!!).filterIsInstance<FakeViewer>().size)
        } finally {
            fileTopicsPanel.dispose()
        }
    }

    @Test
    fun `files without summaries still appear with a placeholder`() {
        val panel = panel(summaries = null)
        assertEquals(2, panel.sectionCount)
        assertTrue(panel.wall(fileA.path)!!.blocks.isEmpty())
        assertNotNull(panel.sectionView(0))
    }

    @Test
    fun `a code sentence shows its source lines with context and the cited lines highlighted`() {
        val text = (1..30).joinToString("\n") { "line $it" } + "\n"
        val file = CodeFile("src/Code.kt", "/repo/src/Code.kt", text)
        val atoms = sourceAtoms(listOf(AtomSourceFile(file.path, file.text, listOf(AtomDeclaration("Code.run", "function", 10..20)))))
        val unit = AtomUnit.of(listOf(atoms.single { it.label == "Code.run" }))
        val store =
            AtomSummaries(
                atoms.map { AtomUnit.of(listOf(it)) },
                mapOf(unit.id to Summary(listOf(SummarySegment("Runs it.", listOf(SummarySource.Rows(12, 13)))))),
            )
        val panel = panel(ReviewTopics(listOf(file)), store, sources = listOf(file))
        hoverAt(panel, sentence(panel, unit, 0))
        val view = allDescendants(panel.shownNote()!!).filterIsInstance<SourceTextView>().single()
        assertEquals(setOf(12, 13), view.highlightedLines)
        assertEquals(6, view.lineCount)
        assertEquals("line 10", view.line(0))
    }

    @Test
    fun `long whole diff previews offer working expand and open actions`() {
        val rows = (1..450).joinToString("\n") { "+added line $it" }
        val longPatch = "@@ -1,0 +1,450 @@\n$rows\n"
        val longFile = ReviewFile("src/Long.kt", "/repo/src/Long.kt", null, "added", longPatch, "l1")
        var opened: String? = null
        val cards = AtomSourceCards(null, null, openFile = { opened = it }) { 400 }
        val component = cards.file(longFile, 600, 1.0)
        val initialView = allDescendants(component).filterIsInstance<PatchView>().single()
        assertEquals(PatchView.MAX_LINES, initialView.lineCount)
        assertEquals(51, initialView.hiddenLines)

        val moreLink = allDescendants(component).filterIsInstance<ActionLink>().single { it.name == "atom-diff-more" }
        val openLink = allDescendants(component).filterIsInstance<ActionLink>().single { it.name == "atom-diff-open" }
        openLink.doClick()
        assertEquals(longFile.path, opened)

        moreLink.doClick()
        val expandedView = allDescendants(component).filterIsInstance<PatchView>().single()
        assertEquals(451, expandedView.lineCount)
        assertEquals(0, expandedView.hiddenLines)
        assertTrue(allDescendants(component).filterIsInstance<ActionLink>().none { it.name == "atom-diff-more" })
    }

    @Test
    fun `topic card materializes only initial files and loads remaining slots on demand`() {
        val many =
            (1..10).map { i ->
                CodeFile("src/F$i.kt", "/repo/src/F$i.kt", (1..25).joinToString("\n") { "fun f${i}_$it() = $it" })
            }
        val cache = AtomSourceIndexCache()
        val cards = AtomSourceCards(null, null, indexes = cache) { 500 }
        val component = cards.files("Core", "10 files", many, 600, 1.0)

        assertEquals(AtomSourceCards.INITIAL_FILES, allDescendants(component).filterIsInstance<SourceTextView>().size)
        val showLinks = allDescendants(component).filterIsInstance<ActionLink>().filter { it.name == "atom-file-show" }
        assertEquals(many.size - AtomSourceCards.INITIAL_FILES, showLinks.size)
        assertNull(cache.cachedTextIndex(many.first()))

        showLinks.first().doClick()
        assertEquals(AtomSourceCards.INITIAL_FILES + 1, allDescendants(component).filterIsInstance<SourceTextView>().size)
        assertEquals(
            many.size - AtomSourceCards.INITIAL_FILES - 1,
            allDescendants(component).filterIsInstance<ActionLink>().count {
                it.name ==
                    "atom-file-show"
            },
        )

        component.setSize(600, 500)
        component.doLayout()
        val scroll = component.scroll!!
        scroll.validate()
        val pos = scroll.viewport.viewPosition
        scroll.viewport.viewPosition = java.awt.Point(pos.x, pos.y + 40)
        val afterScrollCount = allDescendants(component).filterIsInstance<SourceTextView>().size
        assertTrue(afterScrollCount in (AtomSourceCards.INITIAL_FILES + 1) until many.size)
    }

    @Test
    fun `topic card widens when a lazy slot with longer lines is materialized`() {
        val shortFiles =
            (1..AtomSourceCards.INITIAL_FILES).map { i ->
                CodeFile("src/S$i.kt", "/repo/src/S$i.kt", "val a = $i")
            }
        val wideFile =
            CodeFile(
                "src/Wide.kt",
                "/repo/src/Wide.kt",
                "val veryLongLine = \"" + "x".repeat(200) + "\"",
            )
        val cards = AtomSourceCards(null, null) { 500 }
        var widenedCalls = 0
        val card =
            cards.files(
                "Core",
                "${shortFiles.size + 1} files",
                shortFiles + wideFile,
                600,
                1.0,
                onWantedWidthChanged = { widenedCalls++ },
            )
        val initialWanted = card.wantedWidth
        assertTrue(initialWanted > 0)
        assertEquals(0, widenedCalls)

        val showLink = allDescendants(card).filterIsInstance<ActionLink>().single { it.name == "atom-file-show" }
        showLink.doClick()

        assertTrue("Expected card.wantedWidth (${card.wantedWidth}) > initialWanted ($initialWanted)", card.wantedWidth > initialWanted)
        assertEquals(1, widenedCalls)
    }

    @Test
    fun `whole diff card and prewarm cache avoid building patch index synchronously on EDT`() {
        val rows = (1..450).joinToString("\n") { "+added line $it" }
        val patchA = "@@ -1,0 +1,450 @@\n$rows\n"
        val patchB = "@@ -1,0 +1,450 @@\n$rows\n"
        val diffA = ReviewFile("src/A.kt", "/repo/src/A.kt", null, "added", patchA, "a")
        val diffB = ReviewFile("src/B.kt", "/repo/src/B.kt", null, "added", patchB, "b")
        val cache = AtomSourceIndexCache()
        val cards = AtomSourceCards(null, null, indexes = cache) { 400 }

        cards.file(diffA, 600, 1.0)
        assertNull(cache.cachedPatchIndex(diffA))

        var count = 0
        cache.prewarmPatches(listOf(diffA, diffB)) { count++ > 0 }
        assertNotNull(cache.cachedPatchIndex(diffA))
        assertNull(cache.cachedPatchIndex(diffB))
    }

    @Test
    fun `switching atom scope resets camera history and tabs while same scope keeps them`() {
        val longFiles =
            (1..4).map { i ->
                ReviewFile("src/File$i.kt", "/repo/src/File$i.kt", null, "modified", "@@ -1,1 +1,1 @@\n-old$i\n+new$i\n", "f$i")
            }
        val topics = ReviewTopics(longFiles)
        val whole = AtomsContent(longFiles, null, topics, scope = null)
        val card = AtomsCanvasCard(ReviewVocabulary.DIFF, null, { AtomsCanvasActions() }) {}
        try {
            card.card(whole)
            val firstPanel = card.panel!!
            firstPanel.animated = false
            firstPanel.setSize(2600, 300)
            paintOnce(firstPanel)
            val initialCamera = firstPanel.camera

            firstPanel.focusFile(2)
            assertTrue(firstPanel.camera != initialCamera)
            firstPanel.back()
            assertTrue(firstPanel.hasReturnPoint)
            val movedCamera = firstPanel.camera
            val path = longFiles.first().path
            card.view.setFileTab(path, AtomFileTab.SUMMARY)
            card.view.previewTab = AtomPreviewTab.SUMMARY

            val sameScopeUpdated = whole.copy(summaries = AtomSummaries(emptyList()))
            card.card(sameScopeUpdated)
            val rebuiltSameScope = card.panel!!
            assertEquals(movedCamera, rebuiltSameScope.camera)
            assertTrue(rebuiltSameScope.hasReturnPoint)
            assertEquals(AtomFileTab.SUMMARY, card.view.fileTab(path))
            assertEquals(AtomPreviewTab.SUMMARY, card.view.previewTab)

            val scoped = AtomsContent(longFiles.take(1), null, ReviewTopics(longFiles.take(1)), scope = AtomScope(path, setOf(path)))
            card.card(scoped)
            val scopedPanel = card.panel!!
            assertEquals(DocumentCamera(DeepTopicsZoom.INITIAL, 0.0, 0.0), scopedPanel.camera)
            assertFalse(scopedPanel.hasReturnPoint)
            assertEquals(AtomFileTab.ATOMS, card.view.fileTab(path))
            assertEquals(AtomPreviewTab.SOURCE, card.view.previewTab)
        } finally {
            card.dispose()
        }
    }

    @Test
    fun `the source index cache keeps current snapshots and ignores prewarm for retired snapshots`() {
        val old = CodeFile("src/A.kt", "/repo/src/A.kt", "val old = 0")
        val current = CodeFile(old.path, old.absolutePath, "val current = 1")
        val cache = AtomSourceIndexCache()
        cache.textIndex(old)
        cache.textIndex(current)
        cache.prewarmPatches(listOf(fileA, fileB)) { false }
        val currentText = cache.cachedTextIndex(current)
        val currentPatch = cache.cachedPatchIndex(fileA)
        assertNotNull(currentText)
        assertNotNull(currentPatch)

        cache.retain(listOf(current, fileA))
        cache.textIndex(old)
        cache.prewarmPatches(listOf(fileB)) { false }
        assertNull(cache.cachedTextIndex(old))
        assertNull(cache.cachedPatchIndex(fileB))
        assertSame(currentText, cache.cachedTextIndex(current))
        assertSame(currentPatch, cache.cachedPatchIndex(fileA))
    }

    @Test
    fun `source indexes survive new text instances and stay within the cache budget`() {
        val file = CodeFile("A.kt", "/repo/A.kt", "a\nb\n")
        var reads = 0
        val deferred =
            object : ReviewSource by file {
                override val text: String
                    get() {
                        reads++
                        return String(file.text.toCharArray())
                    }
            }
        val cache = AtomSourceIndexCache(budgetBytes = 180)
        val other = CodeFile("B.kt", "/repo/B.kt", "c\nd\n")
        cache.retain(listOf(deferred, other))
        assertEquals(0, reads)
        val original = cache.textIndex(deferred)
        assertEquals("b", original?.slice(2..2))
        assertSame(original, cache.textIndex(deferred))
        assertSame(original, cache.textIndex(file))
        assertEquals(1, reads)
        cache.textIndex(other)
        assertNull(cache.cachedTextIndex(deferred))
        assertNotSame(original, cache.textIndex(deferred))
        assertEquals(2, reads)
    }

    @Test
    fun `a deferred source preview reads in the background and publishes on the EDT`() {
        val file = CodeFile("A.kt", "/repo/A.kt", "val a = 1")
        val deferred =
            object : ReviewSource by file {
                override val textNeedsMaterialization = true
                override val text: String
                    get() {
                        check(!SwingUtilities.isEventDispatchThread())
                        return file.text
                    }
            }
        val rendered = CountDownLatch(1)
        val cards = AtomSourceCards(null, null, onSourceRendered = { rendered.countDown() }) { 500 }
        lateinit var card: AtomSourceCard
        try {
            SwingUtilities.invokeAndWait {
                card = cards.file(deferred, 600, 1.0)
                installAtomsEntryMenu(card) { javax.swing.JPopupMenu() }
                assertTrue(allDescendants(card).none { it is SourceTextView })
            }
            assertTrue("Source preview did not render", rendered.await(10, TimeUnit.SECONDS))
            SwingUtilities.invokeAndWait {
                val source = allDescendants(card).filterIsInstance<SourceTextView>().single()
                assertSame(card.componentPopupMenu, source.componentPopupMenu)
            }
        } finally {
            SwingUtilities.invokeAndWait { cards.dispose() }
        }
    }

    @Test
    fun `a tall sentence card uses the view's height and opens at its top`() {
        val rows = (1..300).joinToString("\n") { "+added line $it" }
        val tallFile = ReviewFile("src/Tall.kt", "/repo/src/Tall.kt", null, "added", "@@ -0,0 +1,300 @@\n$rows\n", "t1")
        val unit = AtomUnit.of(diffAtoms(listOf(tallFile)))
        val store = AtomSummaries(listOf(unit), mapOf(unit.id to Summary(listOf(SummarySegment("Adds it all.", emptyList())))))
        val panel = panel(ReviewTopics(listOf(tallFile)), store, sources = listOf(tallFile))
        try {
            hoverAt(panel, sentence(panel, unit, 0))
            val card = panel.shownNote() as AtomSourceCard
            val margin = JBUI.scale(AtomsPanel.CARD_MARGIN)
            assertEquals(panel.height - 2 * margin, card.height)
            assertEquals(margin, card.y)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `a short sentence card stands beside its sentence and is only as tall as its code`() {
        val panel = panel()
        try {
            val at = sentence(panel, write, 0)
            hoverAt(panel, at)
            val card = panel.shownNote() as AtomSourceCard
            assertTrue(card.height < panel.height / 3)
            assertTrue(
                "the card at ${card.y} is far from its sentence at ${at.y}",
                card.y <= at.y && card.y + card.height >= at.y - JBUI.scale(30),
            )
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `dragging the card's edge widens it for later cards and a double click fits it to its code again`() {
        val view = AtomsReadingState()
        val panel = panel(view = view)
        try {
            hoverAt(panel, sentence(panel, parse, 0))
            val card = panel.shownNote() as AtomSourceCard
            val before = card.width
            val grip = allDescendants(card).single { it.name == "atom-card-grip" }

            fun mouse(
                id: Int,
                xOnScreen: Int,
                clicks: Int = 1,
            ) = grip.dispatchEvent(
                MouseEvent(grip, id, 0, MouseEvent.BUTTON1_DOWN_MASK, 1, 1, xOnScreen, 10, clicks, false, MouseEvent.BUTTON1),
            )
            mouse(MouseEvent.MOUSE_PRESSED, 500)
            mouse(MouseEvent.MOUSE_DRAGGED, 300)
            mouse(MouseEvent.MOUSE_RELEASED, 300)
            assertEquals(before + 200, card.width)
            assertEquals(before + 200, view.cardWidth)

            hoverAt(panel, sentence(panel, write, 0))
            assertEquals(before + 200, panel.shownNote()!!.width)

            mouse(MouseEvent.MOUSE_CLICKED, 300, clicks = 2)
            assertNull(view.cardWidth)
            assertEquals(before, panel.shownNote()!!.width)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `whole file cards name the file with its changed lines and open it`() {
        var opened: String? = null
        val cards = AtomSourceCards(null, null, openFile = { opened = it }) { 400 }
        val card = cards.file(fileA, 600, 1.0)
        val texts = allDescendants(card).filterIsInstance<javax.swing.JLabel>().map { it.text }
        assertTrue(texts.toString(), "Parser.kt" in texts && "src/" in texts && "+3" in texts && "−2" in texts)
        allDescendants(card).filterIsInstance<com.intellij.ui.InplaceButton>().single { it.name == "atom-card-open" }.doClick()
        assertEquals(fileA.path, opened)
    }

    @Test
    fun `topic files share the card's height, a long one scrolling in its own block`() {
        val long = CodeFile("src/Long.kt", "/repo/src/Long.kt", (1..400).joinToString("\n") { "val v$it = $it" })
        val short = CodeFile("src/Short.kt", "/repo/src/Short.kt", "val a = 1\n")
        val cards = AtomSourceCards(null, null) { 1400 }

        fun blockHeight(
            card: AtomSourceCard,
            file: CodeFile,
        ): Int {
            card.setSize(600, card.preferredSize.height)

            fun layOut(container: java.awt.Container) {
                container.doLayout()
                container.components.forEach { (it as? java.awt.Container)?.let(::layOut) }
            }
            layOut(card)
            return allDescendants(card).single { it.name == "atom-file-block:${file.path}" }.height
        }

        // A lone long file fills the card.
        val alone = cards.files("Core", "1 file", listOf(long), 600, 1.0)
        assertEquals(1400, alone.preferredSize.height)
        val aloneBlock = blockHeight(alone, long)
        assertTrue("the lone file's block is $aloneBlock px", aloneBlock > 1400 - JBUI.scale(120))

        // Two files split it, so the short one stays in view below the long one.
        val pair = cards.files("Core", "2 files", listOf(long, short), 600, 1.0)
        val longBlock = blockHeight(pair, long)
        assertTrue("the long file's block is $longBlock px", longBlock in JBUI.scale(AtomSourceCards.FILE_BLOCK_MAX_HEIGHT)..700)
        assertEquals(2, allDescendants(pair).filterIsInstance<SourceTextView>().size)
    }

    private class FakeViewer :
        JPanel(),
        com.intellij.openapi.Disposable {
        var disposed = false

        init {
            preferredSize = java.awt.Dimension(300, 5000)
        }

        override fun dispose() {
            disposed = true
        }
    }

    @Test
    fun `whole files use the native viewer, reused across rebuilds and released once unused`() {
        val created = mutableListOf<FakeViewer>()
        val cards = AtomSourceCards(null, null, nativeViewers = { FakeViewer().also(created::add) }) { 700 }
        val code = (1..10).map { CodeFile("src/C$it.kt", "/repo/src/C$it.kt", "val c = $it\n") }

        val first = cards.file(code[0], 600, 1.0)
        assertTrue(allDescendants(first).filterIsInstance<SourceTextView>().isEmpty())
        assertSame(created.single(), allDescendants(first).filterIsInstance<FakeViewer>().single())
        assertEquals(700, first.preferredSize.height)
        assertEquals(
            com.intellij.util.ui.JBUI
                .scale(AtomSourceCards.SOURCE_MAX_WIDTH),
            first.wantedWidth,
        )

        // A rebuild of the same card, such as on zoom, reuses its viewer.
        cards.released(first)
        val again = cards.file(code[0], 600, 1.2)
        assertEquals(1, created.size)
        assertSame(created.single(), allDescendants(again).filterIsInstance<FakeViewer>().single())

        // Snippets keep painting, so their cited rows stay highlighted; bare patches have no native viewer.
        cards.released(again)
        val rows = AtomSentenceRows(fileB.path, write.kind, listOf(3..3), wholeUnit = false)
        assertTrue(allDescendants(cards.snippet(fileB, rows, "write", null, 600, 1.0)).none { it is FakeViewer })

        var previous: JComponent = cards.file(code[1], 600, 1.0)
        for (file in code.drop(2)) {
            cards.released(previous)
            previous = cards.file(file, 600, 1.0)
        }
        cards.released(previous)
        assertTrue(created.first().disposed)
        // The last card still uses its viewer; a few others wait for the reader to come back.
        assertEquals(AtomSourceCards.KEPT_VIEWERS + 1, created.count { !it.disposed })
        cards.dispose()
        assertTrue(created.all { it.disposed })
    }

    @Test
    fun `viewer pool keys by fingerprint so changed file content gets a new viewer`() {
        val created = mutableListOf<FakeViewer>()
        val cards = AtomSourceCards(null, null, nativeViewers = { FakeViewer().also(created::add) }) { 700 }
        val v1 = CodeFile("src/Same.kt", "/repo/src/Same.kt", "val v = 1\n", fingerprint = "fp-1")
        val v2 = CodeFile("src/Same.kt", "/repo/src/Same.kt", "val v = 2\n", fingerprint = "fp-2")

        val card1 = cards.file(v1, 600, 1.0)
        val viewer1 = allDescendants(card1).filterIsInstance<FakeViewer>().single()
        cards.released(card1)

        val card2 = cards.file(v2, 600, 1.0)
        val viewer2 = allDescendants(card2).filterIsInstance<FakeViewer>().single()
        assertEquals(2, created.size)
        assertNotSame(viewer1, viewer2)

        cards.dispose()
        assertTrue(created.all { it.disposed })
    }

    @Test
    fun `file header facts match before and after index cache prewarm`() {
        val patch = "--- a/src/F.kt\n+++ b/src/F.kt\n@@ -1,2 +1,3 @@\n a\n---counter\n+++counter\n+d\n"
        val diffFile = ReviewFile("src/F.kt", "/repo/src/F.kt", null, "modified", patch, "diff-fp")
        val codeFile = CodeFile("src/C.kt", "/repo/src/C.kt", "line 1\nline 2\nline 3\n", fingerprint = "code-fp")
        val cache = AtomSourceIndexCache()
        val cards = AtomSourceCards(null, null, indexes = cache) { 500 }

        fun factTexts(card: JComponent): List<String> =
            allDescendants(card)
                .filterIsInstance<JComponent>()
                .single { it.name == "atom-card-facts" }
                .let { container -> allDescendants(container).filterIsInstance<JLabel>().mapNotNull { it.text } }

        val diffFactsBefore = factTexts(cards.file(diffFile, 600, 1.0))
        val codeFactsBefore = factTexts(cards.file(codeFile, 600, 1.0))
        assertTrue(diffFactsBefore.containsAll(listOf("+2", "−1")))
        assertTrue(codeFactsBefore.contains("3 lines"))
        assertNull(cache.cachedPatchIndex(diffFile))
        assertNull(cache.cachedTextIndex(codeFile))

        cache.prewarmPatches(listOf(diffFile)) { false }
        cache.textIndex(codeFile)
        assertNotNull(cache.cachedPatchIndex(diffFile))
        assertNotNull(cache.cachedTextIndex(codeFile))

        val diffFactsAfter = factTexts(cards.file(diffFile, 600, 1.0))
        val codeFactsAfter = factTexts(cards.file(codeFile, 600, 1.0))
        assertEquals(diffFactsBefore, diffFactsAfter)
        assertEquals(codeFactsBefore, codeFactsAfter)
        cards.dispose()
    }

    @Test
    fun `tall file and topic cards use the view's height and stay in view like a sentence's`() {
        val rows = (1..300).joinToString("\n") { "+added line $it" }
        val tallFile = ReviewFile("src/Tall.kt", "/repo/src/Tall.kt", null, "added", "@@ -0,0 +1,300 @@\n$rows\n", "t1")
        val sources = listOf(tallFile, fileB)
        val panel =
            panel(
                ReviewTopics(sources, mapOf(tallFile.path to "Core > Big", fileB.path to "Core > Output")),
                summaries = null,
                sources = sources,
            )
        try {
            val margin = JBUI.scale(AtomsPanel.CARD_MARGIN)

            fun assertFillsView(what: String) {
                val card = panel.shownNote() as AtomSourceCard
                assertEquals("$what card height", panel.height - 2 * margin, card.height)
                assertEquals("$what card top", margin, card.y)
            }
            panel.focusFile(index(panel, tallFile.path))
            assertFillsView("file")
            panel.focusItem(panel.railKeys.first { it.startsWith("1:") })
            assertFillsView("topic")
        } finally {
            panel.dispose()
        }
    }

    private fun markTargetAt(
        panel: AtomsPanel,
        unit: AtomUnit,
        segment: Int?,
    ): Pair<JCheckBox, Point> {
        val at = sentence(panel, unit, segment, checkbox = true)
        val target = SwingUtilities.getDeepestComponentAt(panel, at.x.toInt(), at.y.toInt()) as JCheckBox
        val point = SwingUtilities.convertPoint(panel, Point(at.x.toInt(), at.y.toInt()), target)
        return target to point
    }

    private fun enterComponent(
        component: JComponent,
        at: Point = Point(2, 2),
    ) = component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_ENTERED, 0, 0, at.x, at.y, 0, false))

    private fun exitComponent(component: JComponent) =
        component.dispatchEvent(MouseEvent(component, MouseEvent.MOUSE_EXITED, 0, 0, -5, -5, 0, false))

    @Test
    fun `hovering and clicking sentence and block checkboxes preview and pin their matching code`() {
        val panel = panel()
        try {
            clickAt(panel, sentence(panel, write, 0))
            val pinnedWrite = "part:${AtomsPanel.partKey(write, 0)}"
            assertEquals(pinnedWrite, panel.shownNote()!!.name)

            val (sentenceBox, sentencePoint) = markTargetAt(panel, parse, 0)
            enterComponent(sentenceBox, sentencePoint)
            panel.finishHoverDelay()
            assertEquals("part:${AtomsPanel.partKey(parse, 0)}", panel.shownNote()!!.name)
            assertEquals(listOf(3, 4, 5), shownPatches(panel).single().highlightedRows())
            assertEquals(parse.id to 0, panel.wall(fileA.path)!!.active)

            exitComponent(sentenceBox)
            panel.finishHoverDelay()
            assertEquals(pinnedWrite, panel.shownNote()!!.name)

            val (blockBox, blockPoint) = markTargetAt(panel, parse, null)
            enterComponent(blockBox, blockPoint)
            panel.finishHoverDelay()
            assertEquals("part:${AtomsPanel.partKey(parse, null)}", panel.shownNote()!!.name)
            assertEquals((1..6).toList(), shownPatches(panel).single().highlightedRows())
            assertEquals(parse.id to null, panel.wall(fileA.path)!!.active)

            clickAt(blockBox, Point2D.Double(blockPoint.x.toDouble(), blockPoint.y.toDouble()))
            assertTrue(blockBox.isSelected)
            exitComponent(blockBox)
            panel.finishHoverDelay()
            assertEquals("part:${AtomsPanel.partKey(parse, null)}", panel.shownNote()!!.name)

            clickAt(sentenceBox, Point2D.Double(sentencePoint.x.toDouble(), sentencePoint.y.toDouble()))
            assertFalse(sentenceBox.isSelected)
            assertEquals("part:${AtomsPanel.partKey(parse, 0)}", panel.shownNote()!!.name)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `whole file checkbox previews the file, reflects partial state, and toggles all blocks and shared state`() {
        val reviewed = ReviewedFiles().apply { restore(files) }
        val content = AtomsContent(files, summaries(), ReviewTopics(files))
        lateinit var card: AtomsCanvasCard
        lateinit var controls: JPanel
        val updates = mutableListOf<Pair<List<String>, Boolean>>()
        card =
            AtomsCanvasCard(
                ReviewVocabulary.DIFF,
                null,
                { AtomsCanvasActions() },
                reviewed,
                setViewed = { paths, value ->
                    updates += paths to value
                    reviewed.set(paths, value)
                    card.syncReviewed()
                },
            ) { controls = card.card(content) }
        controls = card.card(content)

        fun prepare(): AtomsPanel =
            card.panel!!.apply {
                animated = false
                setSize(2600, 1400)
                zoomTo(1.0, Point(0, 0))
                paintOnce(this)
            }

        fun filter() = allDescendants(controls).filterIsInstance<JCheckBox>().single { it.name == "atoms-only-unviewed" }

        try {
            var panel = prepare()
            val fileMark = panel.fileMark(fileA.path)!!
            val gutter = panel.wall(fileA.path)!!.marks
            val sentenceBox = gutter.getComponent(1) as JCheckBox
            val closeBlockBox = gutter.getComponent(3) as JCheckBox

            assertFalse(fileMark.isSelected)
            assertFalse(fileMark.accessibleContext.accessibleStateSet.contains(AccessibleState.INDETERMINATE))
            assertSame(fileMark, SwingUtilities.getDeepestComponentAt(panel, fileMark.x + 2, fileMark.y + 2))

            enterComponent(fileMark)
            panel.finishHoverDelay()
            assertEquals("summary:${fileA.path}", panel.shownNote()!!.name)
            exitComponent(fileMark)
            panel.finishHoverDelay()
            assertNull(panel.shownNote())

            // Partial sentence mark makes the whole-file checkbox indeterminate.
            val sp =
                SwingUtilities.convertPoint(
                    panel,
                    Point(sentence(panel, parse, 0, checkbox = true).x.toInt(), sentence(panel, parse, 0, checkbox = true).y.toInt()),
                    sentenceBox,
                )
            clickAt(sentenceBox, Point2D.Double(sp.x.toDouble(), sp.y.toDouble()))
            assertTrue(fileMark.accessibleContext.accessibleStateSet.contains(AccessibleState.INDETERMINATE))
            assertFalse(fileMark.isSelected)

            // Clicking from indeterminate marks the entire file viewed, updates shared state, and pins the file preview.
            clickAt(fileMark, Point2D.Double(2.0, fileMark.height / 2.0))
            panel = prepare()
            val refreshedMark = panel.fileMark(fileA.path)!!
            assertTrue(refreshedMark.isSelected)
            assertFalse(refreshedMark.accessibleContext.accessibleStateSet.contains(AccessibleState.INDETERMINATE))
            assertEquals(listOf(listOf(fileA.path) to true), updates)
            assertTrue(reviewed.isReviewed(fileA.path))
            assertEquals("summary:${fileA.path}", panel.shownNote()!!.name)
            val refreshedGutter = panel.wall(fileA.path)!!.marks
            assertTrue((0 until refreshedGutter.componentCount).all { (refreshedGutter.getComponent(it) as JCheckBox).isSelected })

            // Clicking while checked unmarks the whole file and all its blocks.
            clickAt(refreshedMark, Point2D.Double(2.0, refreshedMark.height / 2.0))
            panel = prepare()
            assertFalse(panel.fileMark(fileA.path)!!.isSelected)
            assertFalse(reviewed.isReviewed(fileA.path))
            assertEquals(listOf(listOf(fileA.path) to true, listOf(fileA.path) to false), updates)

            // Marking all blocks manually checks the whole-file checkbox too.
            val parseBlock = panel.wall(fileA.path)!!.marks.getComponent(0) as JCheckBox
            val closeBlock = panel.wall(fileA.path)!!.marks.getComponent(3) as JCheckBox
            clickAt(parseBlock, Point2D.Double(2.0, 2.0))
            assertTrue(
                panel
                    .fileMark(fileA.path)!!
                    .accessibleContext.accessibleStateSet
                    .contains(AccessibleState.INDETERMINATE),
            )
            clickAt(closeBlock, Point2D.Double(2.0, 2.0))
            panel = prepare()
            assertTrue(panel.fileMark(fileA.path)!!.isSelected)
            assertTrue(reviewed.isReviewed(fileA.path))

            // Show only unviewed hides the viewed file, and marking the remaining file hides it too.
            filter().doClick()
            panel = prepare()
            assertNull(panel.wall(fileA.path))
            assertNotNull(panel.wall(fileB.path))
            val fileBMark = panel.fileMark(fileB.path)!!
            clickAt(fileBMark, Point2D.Double(2.0, fileBMark.height / 2.0))
            panel = prepare()
            assertNull(panel.wall(fileB.path))
            assertTrue(reviewed.isReviewed(fileB.path))
        } finally {
            card.dispose()
        }
    }

    @Test
    fun `whole file checkbox works without summaries and filters with show only unviewed`() {
        val content = AtomsContent(files, summaries = null, ReviewTopics(files))
        lateinit var card: AtomsCanvasCard
        lateinit var controls: JPanel
        card =
            AtomsCanvasCard(ReviewVocabulary.DIFF, null, { AtomsCanvasActions() }) {
                controls = card.card(content)
            }
        controls = card.card(content)
        try {
            val panel =
                card.panel!!.apply {
                    animated = false
                    setSize(2600, 1400)
                    zoomTo(1.0, Point(0, 0))
                    paintOnce(this)
                }
            val filter = allDescendants(controls).filterIsInstance<JCheckBox>().single { it.name == "atoms-only-unviewed" }
            filter.doClick()
            val filteredPanel =
                card.panel!!.apply {
                    animated = false
                    setSize(2600, 1400)
                    zoomTo(1.0, Point(0, 0))
                    paintOnce(this)
                }
            val markA = filteredPanel.fileMark(fileA.path)!!
            assertFalse(markA.isSelected)
            clickAt(markA, Point2D.Double(2.0, markA.height / 2.0))
            assertNull(card.panel!!.wall(fileA.path))
            assertNotNull(card.panel!!.wall(fileB.path))
        } finally {
            card.dispose()
        }
    }

    private fun foldingPanel(
        view: AtomsReadingState,
        now: () -> Long,
        refresh: () -> Unit = {},
        height: Int = 1400,
        cameraY: Double = 0.0,
    ): AtomsPanel =
        AtomsPanel(
            AtomsContent(files, summaries(), ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))),
            view,
            AtomsPanelActions(refresh = refresh),
            memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, cameraY) },
        ).apply {
            animated = true
            clock = now
            setSize(2600, height)
            paintOnce(this)
        }

    @Test
    fun `a viewed sentence waits, then folds in place while the reader's place stays put`() {
        var now = 1_000L
        var refreshes = 0
        val view = AtomsReadingState().apply { showOnlyUnviewed = true }
        val probe = foldingPanel(view, { now })
        val closeTop = probe.sectionBodyTop(index(probe, fileA.path))!! + probe.wall(fileA.path)!!.blockTop(close.id)!!
        probe.dispose()

        val panel = foldingPanel(view, { now }, refresh = { refreshes++ }, height = 40, cameraY = closeTop - 6.0)
        try {
            assertEquals(closeTop - 6.0, panel.camera.y, 0.5)
            val wall = panel.wall(fileA.path)!!
            val sentenceBox = wall.marks.getComponent(1) as JCheckBox
            sentenceBox.doClick()

            // The mark lands at once; the row keeps its place while the reader may take it back.
            assertTrue(sentenceBox.isSelected)
            now += 300
            panel.stepTransitionsNow()
            assertTrue(wall.describe().first().contains("Replaces b with c and d."))
            assertTrue(sentenceBox.isVisible)

            now += AtomRowTransitions.HOLD_MS
            panel.stepTransitionsNow()
            now += AtomRowTransitions.COLLAPSE_MS / 2
            panel.stepTransitionsNow()
            assertFalse("a folding row takes no clicks", sentenceBox.isVisible)
            now += AtomRowTransitions.COLLAPSE_MS
            panel.stepTransitionsNow()

            assertEquals(listOf("${parse.id}: This keeps parsing lenient.", "${close.id}: Renames y to z."), wall.describe())
            val closeNow = panel.sectionBodyTop(index(panel, fileA.path))!! + wall.blockTop(close.id)!!
            assertTrue("the block below moved up in the document", closeNow < closeTop)
            assertEquals("but stays where the reader saw it", 6.0, closeNow - panel.camera.y, 1.0)
            assertEquals("no rebuild while every file stays", 0, refreshes)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `taking a mark back before the wait ends keeps the row`() {
        var now = 1_000L
        val panel = foldingPanel(AtomsReadingState().apply { showOnlyUnviewed = true }, { now })
        try {
            val wall = panel.wall(fileA.path)!!
            val sentenceBox = wall.marks.getComponent(1) as JCheckBox
            sentenceBox.doClick()
            now += 300
            panel.stepTransitionsNow()
            sentenceBox.doClick()
            now += 5_000
            panel.stepTransitionsNow()
            assertTrue(wall.describe().first().contains("Replaces b with c and d."))
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `a file that is all viewed folds away whole, then the page is rebuilt`() {
        var now = 1_000L
        var refreshes = 0
        val panel = foldingPanel(AtomsReadingState().apply { showOnlyUnviewed = true }, { now }, refresh = { refreshes++ })
        try {
            val index = index(panel, fileB.path)
            val full = panel.sectionBounds(index)!!.height
            panel.fileMark(fileB.path)!!.doClick()
            panel.stepTransitionsNow()
            assertEquals(full, panel.sectionBounds(index)!!.height)
            now += AtomRowTransitions.HOLD_MS
            panel.stepTransitionsNow()
            now += AtomRowTransitions.COLLAPSE_MS / 2
            panel.stepTransitionsNow()
            assertTrue(panel.sectionBounds(index)!!.height in 1 until full)
            assertEquals(0, refreshes)
            now += AtomRowTransitions.COLLAPSE_MS
            panel.stepTransitionsNow()
            assertEquals(0, panel.sectionBounds(index)!!.height)
            assertEquals(1, refreshes)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `turning the filter on folds viewed rows first, and turning it off unfolds them`() {
        var now = 1_000L
        var refreshes = 0
        val view = AtomsReadingState()
        val panel = foldingPanel(view, { now }, refresh = { refreshes++ })
        try {
            (panel.wall(fileA.path)!!.marks.getComponent(1) as JCheckBox).doClick()
            view.showOnlyUnviewed = true
            assertTrue(panel.hideViewed())
            now += AtomRowTransitions.COLLAPSE_MS
            panel.stepTransitionsNow()
            assertFalse(
                panel
                    .wall(fileA.path)!!
                    .describe()
                    .first()
                    .contains("Replaces b with c and d."),
            )
            assertEquals(1, refreshes)
        } finally {
            panel.dispose()
        }

        view.showOnlyUnviewed = false
        view.revealViewed = true
        val revealed = foldingPanel(view, { now })
        try {
            assertFalse(view.revealViewed)
            assertFalse(
                revealed
                    .wall(fileA.path)!!
                    .describe()
                    .first()
                    .contains("Replaces b with c and d."),
            )
            revealed.stepTransitionsNow()
            now += AtomRowTransitions.EXPAND_MS
            revealed.stepTransitionsNow()
            assertTrue(
                revealed
                    .wall(fileA.path)!!
                    .describe()
                    .first()
                    .contains("Replaces b with c and d."),
            )
        } finally {
            revealed.dispose()
        }
    }

    private fun reviewSummaries(
        sources: List<dev.insight.review.ReviewSource> = files,
        fileTexts: Map<String, String> = mapOf(fileA.path to "Parses input tokens.", fileB.path to "Writes formatted output."),
    ): ReviewSummaries {
        val tree = buildSummaryTree(sources)
        val texts =
            tree.nodes
                .mapNotNull { node ->
                    if (node.kind == SummaryKind.FILE) fileTexts[node.path]?.let { node.id to Summary.plain(it) } else null
                }.toMap()
        return ReviewSummaries(tree, texts)
    }

    private fun topicSummaries(
        topics: ReviewTopics,
        byIdentity: Map<String, String>,
        grouping: Boolean = false,
    ): ReviewSummaries {
        val raw = buildTopicSummaryTree(topics)
        val tree = if (grouping) raw.asGrouping() else raw
        val texts =
            tree.nodes
                .mapNotNull { node ->
                    byIdentity[node.identity]?.let { node.id to Summary.plain(it) }
                }.toMap()
        return ReviewSummaries(tree, texts)
    }

    private fun tabStrip(card: AtomSourceCard) = allDescendants(card).firstOrNull { it.name == "atom-preview-tabs" }

    private fun sourceTab(card: AtomSourceCard) =
        allDescendants(card).filterIsInstance<JToggleButton>().single { it.name == "atom-preview-tab-source" }

    private fun summaryTab(card: AtomSourceCard) =
        allDescendants(card).filterIsInstance<JToggleButton>().single { it.name == "atom-preview-tab-summary" }

    private fun headerCenter(
        panel: AtomsPanel,
        path: String,
    ): Point2D {
        val section = panel.sectionBounds(index(panel, path))!!
        return panel.screenOf(Point2D.Double(section.x + 80.0, section.y + 8.0))
    }

    @Test
    fun `sentence preview never shows tabs even when file and topic summaries exist`() {
        val topics = ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))
        val revSummaries = reviewSummaries()
        val topSummaries = topicSummaries(topics, mapOf("topic:core" to "Core changes.", "topic:core > parsing" to "Parsing changes."))
        val view = AtomsReadingState().apply { previewTab = AtomPreviewTab.SUMMARY }
        val panel =
            AtomsPanel(
                AtomsContent(files, summaries(), topics, reviewSummaries = revSummaries, topicSummaries = topSummaries),
                view,
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            hoverAt(panel, sentence(panel, parse, 0))
            val card = panel.shownNote() as AtomSourceCard
            assertEquals("part:${AtomsPanel.partKey(parse, 0)}", card.name)
            assertNull(tabStrip(card))
            assertEquals(AtomPreviewTab.SOURCE, card.activeTab)
            assertEquals(AtomPreviewTab.SUMMARY, view.previewTab)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `file header preview shows conditional Diff or Source and Summary tabs and switches content`() {
        val topics = ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))
        val revSummaries = reviewSummaries(files, mapOf(fileA.path to "Parses input cleanly."))
        val view = AtomsReadingState()
        val panel =
            AtomsPanel(
                AtomsContent(files, summaries(), topics, reviewSummaries = revSummaries),
                view,
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            hoverAt(panel, headerCenter(panel, fileA.path))
            val card = panel.shownNote() as AtomSourceCard
            assertNotNull(tabStrip(card))
            assertEquals("Diff", sourceTab(card).text)
            assertEquals("Summary", summaryTab(card).text)
            assertEquals(AtomPreviewTab.SOURCE, card.activeTab)
            assertTrue(card.scroll!!.isVisible)

            summaryTab(card).doClick()
            assertEquals(AtomPreviewTab.SUMMARY, card.activeTab)
            assertEquals(AtomPreviewTab.SUMMARY, view.previewTab)
            assertFalse(card.scroll!!.isVisible)
            val summaryText = allDescendants(card).filterIsInstance<WrappedText>().single { it.name == "atom-file-summary" }
            assertEquals("Parses input cleanly.", summaryText.text)
            assertTrue(summaryText.isVisible)

            sourceTab(card).doClick()
            assertEquals(AtomPreviewTab.SOURCE, card.activeTab)
            assertEquals(AtomPreviewTab.SOURCE, view.previewTab)
            assertTrue(card.scroll!!.isVisible)
        } finally {
            panel.dispose()
        }

        // CodeFile uses "Source" as the source tab label.
        val codeFile = CodeFile("src/Parser.kt", "/repo/src/Parser.kt", "fun parse() = 1\n")
        val codeCards = AtomSourceCards(null, null) { 400 }
        val codeCard = codeCards.file(codeFile, 600, 1.0, summary = "Defines parse().")
        assertNotNull(tabStrip(codeCard))
        assertEquals("Source", sourceTab(codeCard).text)
        assertEquals("Summary", summaryTab(codeCard).text)
    }

    @Test
    fun `file header preview without a file summary shows no tabs even when previewTab is SUMMARY`() {
        val topics = ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))
        val revSummaries = reviewSummaries(files, mapOf(fileA.path to "Only A has a summary."))
        val view = AtomsReadingState().apply { previewTab = AtomPreviewTab.SUMMARY }
        val panel =
            AtomsPanel(
                AtomsContent(files, summaries(), topics, reviewSummaries = revSummaries),
                view,
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            hoverAt(panel, headerCenter(panel, fileB.path))
            val card = panel.shownNote() as AtomSourceCard
            assertEquals("summary:${fileB.path}", card.name)
            assertNull(tabStrip(card))
            assertEquals(AtomPreviewTab.SOURCE, card.activeTab)
            assertTrue(card.scroll!!.isVisible)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `topic and subtopic preview cards show only their own level summary and label Grouping cards as Group summary`() {
        val topics = ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))
        val revSummaries = reviewSummaries()
        val topSummaries =
            topicSummaries(
                topics,
                mapOf(
                    "topic:core" to "Core pipeline updates.",
                    "topic:core > parsing" to "Parsing changes.",
                ),
            )
        val view = AtomsReadingState().apply { previewTab = AtomPreviewTab.SUMMARY }

        val topicsPanel =
            AtomsPanel(
                AtomsContent(
                    files,
                    summaries(),
                    topics,
                    grouping = AtomGrouping.TOPICS,
                    reviewSummaries = revSummaries,
                    topicSummaries = topSummaries,
                ),
                view,
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            val core = topicsPanel.railCardOnScreen("0:core")!!
            hoverAt(topicsPanel, Point2D.Double(core.centerX, core.centerY))
            val topCard = topicsPanel.shownNote() as AtomSourceCard
            assertNotNull(tabStrip(topCard))
            assertEquals(AtomPreviewTab.SUMMARY, topCard.activeTab)
            val label = allDescendants(topCard).filterIsInstance<JLabel>().single { it.name == "atom-topic-summary-label" }
            assertEquals("Topic summary", label.text)
            val topicText = allDescendants(topCard).filterIsInstance<WrappedText>().single { it.name == "atom-topic-summary" }
            assertEquals("Core pipeline updates.", topicText.text)
            assertTrue(
                allDescendants(topCard)
                    .filterIsInstance<WrappedText>()
                    .none { it.name?.startsWith("atom-file-summary:") == true },
            )

            // Subtopic card shows only its own subtopic summary, without parent or per-file summaries.
            val parsing = topicsPanel.railCardOnScreen("1:core > parsing")!!
            hoverAt(topicsPanel, Point2D.Double(parsing.centerX, parsing.centerY))
            val subCard = topicsPanel.shownNote() as AtomSourceCard
            assertNotNull(tabStrip(subCard))
            assertEquals(AtomPreviewTab.SUMMARY, subCard.activeTab)
            val subText = allDescendants(subCard).filterIsInstance<WrappedText>().single { it.name == "atom-topic-summary" }
            assertEquals("Parsing changes.", subText.text)
            assertTrue(
                allDescendants(subCard)
                    .filterIsInstance<WrappedText>()
                    .none { it.name?.startsWith("atom-file-summary:") == true },
            )
        } finally {
            topicsPanel.dispose()
        }

        val groupingSummaries = topicSummaries(topics, mapOf("topic:core" to "Shared refactor."), grouping = true)
        val groupingPanel =
            AtomsPanel(
                AtomsContent(
                    files,
                    summaries(),
                    topics,
                    grouping = AtomGrouping.GROUPING,
                    groupingChoice = true,
                    reviewSummaries = revSummaries,
                    topicSummaries = groupingSummaries,
                ),
                view,
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            val core = groupingPanel.railCardOnScreen("0:core")!!
            hoverAt(groupingPanel, Point2D.Double(core.centerX, core.centerY))
            val card = groupingPanel.shownNote() as AtomSourceCard
            val label = allDescendants(card).filterIsInstance<JLabel>().single { it.name == "atom-topic-summary-label" }
            assertEquals("Group summary", label.text)
            val topicText = allDescendants(card).filterIsInstance<WrappedText>().single { it.name == "atom-topic-summary" }
            assertEquals("Shared refactor.", topicText.text)
        } finally {
            groupingPanel.dispose()
        }
    }

    @Test
    fun `topic card preview without its own summary shows no tabs even when file summaries exist`() {
        val topics = ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))
        val revSummaries = reviewSummaries()
        val panel =
            AtomsPanel(
                AtomsContent(files, summaries(), topics, reviewSummaries = revSummaries),
                AtomsReadingState().apply { previewTab = AtomPreviewTab.SUMMARY },
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            val core = panel.railCardOnScreen("0:core")!!
            hoverAt(panel, Point2D.Double(core.centerX, core.centerY))
            val card = panel.shownNote() as AtomSourceCard
            assertNull(tabStrip(card))
            assertEquals(AtomPreviewTab.SOURCE, card.activeTab)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `previewTab persists across file headers and topic cards while atom snippets show no tabs`() {
        val topics = ReviewTopics(files, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))
        val revSummaries = reviewSummaries()
        val topSummaries = topicSummaries(topics, mapOf("topic:core" to "Core summary."))
        val view = AtomsReadingState()
        val panel =
            AtomsPanel(
                AtomsContent(files, summaries(), topics, reviewSummaries = revSummaries, topicSummaries = topSummaries),
                view,
                AtomsPanelActions(),
                memory = CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            hoverAt(panel, headerCenter(panel, fileA.path))
            val fileCard = panel.shownNote() as AtomSourceCard
            summaryTab(fileCard).doClick()
            assertEquals(AtomPreviewTab.SUMMARY, view.previewTab)

            // Moving to a topic card keeps the Summary tab selected.
            val core = panel.railCardOnScreen("0:core")!!
            hoverAt(panel, Point2D.Double(core.centerX, core.centerY))
            val topicCard = panel.shownNote() as AtomSourceCard
            assertEquals(AtomPreviewTab.SUMMARY, topicCard.activeTab)

            // Moving to a sentence snippet hides tabs and does not reset previewTab.
            hoverAt(panel, sentence(panel, parse, 0))
            val snippetCard = panel.shownNote() as AtomSourceCard
            assertNull(tabStrip(snippetCard))
            assertEquals(AtomPreviewTab.SOURCE, snippetCard.activeTab)
            assertEquals(AtomPreviewTab.SUMMARY, view.previewTab)

            // Returning to another file header restores the Summary tab.
            hoverAt(panel, headerCenter(panel, fileB.path))
            val otherFileCard = panel.shownNote() as AtomSourceCard
            assertEquals(AtomPreviewTab.SUMMARY, otherFileCard.activeTab)
        } finally {
            panel.dispose()
        }
    }

    @Test
    fun `file block header shows Atoms and Summary tabs when a file summary exists and switches between them`() {
        val reviewed = ReviewedFiles().apply { restore(files) }
        // Keep the block tall enough that zooming out constrains the header's width before its height.
        val parserSummary = List(10) { "Whole file summary for Parser." }.joinToString("\n")
        val revSummaries = reviewSummaries(files, mapOf(fileA.path to parserSummary))
        val content = AtomsContent(files, summaries(), ReviewTopics(files), reviewSummaries = revSummaries)
        lateinit var card: AtomsCanvasCard
        val updates = mutableListOf<Pair<List<String>, Boolean>>()
        card =
            AtomsCanvasCard(
                ReviewVocabulary.DIFF,
                null,
                { AtomsCanvasActions() },
                reviewed,
                setViewed = { paths, value ->
                    updates += paths to value
                    reviewed.set(paths, value)
                    card.syncReviewed()
                },
            ) { card.card(content) }
        card.card(content)

        fun prepare(): AtomsPanel =
            card.panel!!.apply {
                animated = false
                setSize(2600, 1400)
                zoomTo(1.0, Point(0, 0))
                paintOnce(this)
            }

        fun headerTabAreas(
            panel: AtomsPanel,
            path: String,
        ): Map<String, java.awt.geom.Rectangle2D> {
            val section = panel.sectionBounds(index(panel, path))!!
            val top = panel.screenOf(Point2D.Double(section.x.toDouble(), section.y.toDouble())).y
            val bottom = top + JBUI.scale(40)
            return panel
                .linkAreas()
                .filter { (label, area) ->
                    (label == "Atoms" || label == "Summary") && area.centerY in top..bottom
                }.toMap()
        }

        try {
            var panel = prepare()
            val tabsA = headerTabAreas(panel, fileA.path)
            assertEquals(setOf("Atoms", "Summary"), tabsA.keys)
            // fileB has no file summary, so no Atoms/Summary tabs appear in its header.
            assertTrue(headerTabAreas(panel, fileB.path).isEmpty())

            assertFalse(panel.wall(fileA.path)!!.showingFileSummary)
            assertTrue(panel.wall(fileA.path)!!.blocks.isNotEmpty())

            // Pin a sentence in fileA first, then switch fileA to Summary.
            clickAt(panel, sentence(panel, parse, 0))
            assertEquals("part:${AtomsPanel.partKey(parse, 0)}", panel.shownNote()!!.name)

            val summaryHit = tabsA.getValue("Summary")
            clickAt(panel, Point2D.Double(summaryHit.centerX, summaryHit.centerY))
            panel = prepare()

            val wallA = panel.wall(fileA.path)!!
            assertTrue(wallA.showingFileSummary)
            assertTrue(wallA.blocks.isEmpty())
            assertEquals(0, wallA.marks.componentCount)
            assertEquals(listOf("summary: $parserSummary"), wallA.describe())
            assertNull(panel.shownNote())
            assertNull(card.view.pinned)

            // Hovering the summary previews the whole file and highlights it; clicking pins it.
            val summaryPoint = {
                val index = index(panel, fileA.path)
                val section = panel.sectionBounds(index)!!
                panel.screenOf(Point2D.Double(section.x + 1 + 30.0, panel.sectionBodyTop(index)!! + 15.0))
            }
            hoverAt(panel, summaryPoint())
            assertEquals("part:${AtomsPanel.fileSummaryKey(fileA.path)}", panel.shownNote()!!.name)
            assertTrue(panel.wall(fileA.path)!!.fileActive)
            clickAt(panel, summaryPoint())
            assertEquals(AtomsPanel.fileSummaryKey(fileA.path), card.view.pinned)

            // Switching tabs drops the pin.
            val atomsFromSummary = headerTabAreas(panel, fileA.path).getValue("Atoms")
            clickAt(panel, Point2D.Double(atomsFromSummary.centerX, atomsFromSummary.centerY))
            panel = prepare()
            assertNull(card.view.pinned)
            val summaryAgain = headerTabAreas(panel, fileA.path).getValue("Summary")
            clickAt(panel, Point2D.Double(summaryAgain.centerX, summaryAgain.centerY))
            panel = prepare()
            assertTrue(panel.wall(fileA.path)!!.showingFileSummary)

            // fileB stays in Atoms mode with its atom blocks intact.
            val wallB = panel.wall(fileB.path)!!
            assertFalse(wallB.showingFileSummary)
            assertTrue(wallB.blocks.isNotEmpty())

            // Whole-file viewed checkbox still toggles viewed state in Summary mode.
            val fileMark = panel.fileMark(fileA.path)!!
            clickAt(fileMark, Point2D.Double(2.0, fileMark.height / 2.0))
            panel = prepare()
            assertTrue(panel.fileMark(fileA.path)!!.isSelected)
            assertTrue(reviewed.isReviewed(fileA.path))
            assertEquals(listOf(listOf(fileA.path) to true), updates)

            fun zoomHeaderTo(zoom: Double) {
                panel.zoomTo(zoom, Point(0, 0))
                paintOnce(panel)
            }

            fun fileTitleArea() = panel.linkAreas().single { (label, _) -> label == "Parser.kt" }.second

            // Keep the tabs at a zoomed-out level where they still fit alongside the full filename.
            zoomHeaderTo(0.45)
            val title = fileTitleArea()
            val zoomedTabs = headerTabAreas(panel, fileA.path)
            assertEquals(setOf("Atoms", "Summary"), zoomedTabs.keys)
            assertTrue(zoomedTabs.values.all { it.minX >= title.maxX })

            // A narrower header gives the filename the tabs' space without changing the selected view.
            zoomHeaderTo(0.17)
            assertTrue(headerTabAreas(panel, fileA.path).isEmpty())
            assertEquals(title.width, fileTitleArea().width, 0.01)
            assertTrue(panel.wall(fileA.path)!!.showingFileSummary)

            // Switch fileA back to Atoms.
            zoomHeaderTo(0.45)
            val atomsHit = headerTabAreas(panel, fileA.path).getValue("Atoms")
            clickAt(panel, Point2D.Double(atomsHit.centerX, atomsHit.centerY))
            panel = prepare()

            val restoredWallA = panel.wall(fileA.path)!!
            assertFalse(restoredWallA.showingFileSummary)
            assertTrue(restoredWallA.blocks.isNotEmpty())
            assertTrue(restoredWallA.marks.componentCount > 0)
        } finally {
            card.dispose()
        }
    }
}

internal fun AtomsPanel.wall(path: String): AtomWallBody? =
    (0 until sectionCount).firstOrNull { sectionPath(it) == path }?.let { sectionView(it) as? AtomWallBody }

private fun AtomsPanel.fileMark(path: String): AtomFileMark? =
    components.filterIsInstance<AtomFileMark>().firstOrNull { it.name == "atoms-file-viewed:$path" }
