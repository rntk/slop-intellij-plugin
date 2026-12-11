package dev.insight.review.ui

import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.codereview.CodeFile
import dev.insight.context.ContextKeys
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReviewDestination
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.review.Summary
import dev.insight.review.SummaryKind
import dev.insight.review.SummaryNode
import dev.insight.review.SummarySegment
import dev.insight.review.SummarySource
import dev.insight.review.atoms.AtomDeclaration
import dev.insight.review.atoms.AtomDocument
import dev.insight.review.atoms.AtomSourceFile
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.diffAtoms
import dev.insight.review.atoms.sourceAtoms
import dev.insight.review.buildSummaryTree
import dev.insight.review.buildTopicSummaryTree
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.geom.Point2D
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

class AtomsContextPickerTest : BasePlatformTestCase() {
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
    private val beforeA =
        (1..25).joinToString("\n", postfix = "\n") {
            if (it == 2) {
                "b"
            } else if (it == 21) {
                "y"
            } else {
                "line$it"
            }
        }
    private val afterA =
        (1..26).joinToString("\n", postfix = "\n") {
            if (it == 2) {
                "c\nd"
            } else if (it == 22) {
                "z"
            } else {
                "line$it"
            }
        }
    private val patchB = "@@ -5,1 +5,1 @@ fun write\n-old\n+new\n"
    private val fileA = ReviewFile("src/Parser.kt", "/repo/src/Parser.kt", null, "modified", patchA, "a1", beforeA, afterA)
    private val fileB = ReviewFile("src/Writer.kt", "/repo/src/Writer.kt", null, "modified", patchB, "b1", "old\n", "new\n")
    private val diffFiles = listOf(fileA, fileB)
    private val diffUnits = diffAtoms(diffFiles).map { AtomUnit.of(listOf(it)) }
    private val parseUnit = diffUnits.first { it.path == fileA.path && it.rows.first == 1 }

    private val codeText = "package sample\n\nfun greet(): String {\n    return \"hi\"\n}\n"
    private val codeFile = CodeFile("src/Greet.kt", "/repo/src/Greet.kt", codeText, "c1")
    private val codeUnit =
        AtomUnit.of(
            sourceAtoms(
                listOf(
                    AtomSourceFile(
                        codeFile.path,
                        codeText,
                        listOf(AtomDeclaration("greet", "function", 3..5)),
                    ),
                ),
            ),
        )

    private fun diffSummaries(): AtomSummaries =
        AtomSummaries(
            diffUnits,
            mapOf(
                parseUnit.id to
                    Summary(
                        listOf(
                            SummarySegment("Replaces b with c and d. ", listOf(SummarySource.Rows(4, 5))),
                            SummarySegment("Keeps context.", emptyList()),
                        ),
                    ),
            ),
        )

    private fun codeSummaries(): AtomSummaries =
        AtomSummaries(
            listOf(codeUnit),
            mapOf(
                codeUnit.id to
                    Summary(
                        listOf(
                            SummarySegment("Returns greeting.", listOf(SummarySource.Rows(4, 4))),
                        ),
                    ),
            ),
        )

    fun testAtomTopicContextPickCoversMultiFileAndSingleFileTopics() {
        var wallOpened: Pair<List<String>, String>? = null
        var canvasOpened: SummaryNode? = null
        val host =
            AtomsContextHost(
                openOnCanvas = { node -> canvasOpened = node },
                openOnWall = { files, title -> wallOpened = files.map { it.path } to title },
                reviewDestinations = { mapOf(ReviewDestination.ATOMS to {}) },
            )

        val multiPick = atomTopicContextPick(project, "Core > Parsing", diffFiles, host)!!
        assertEquals(listOf(ContextScopeKind.CHANGE), multiPick.candidates.map { it.kind })
        val multiScope = multiPick.candidates.single()
        assertEquals(listOf(fileA.path, fileB.path), multiScope.files)
        assertEquals(2, multiPick.data[ContextKeys.LINKED_FILES]?.size)
        assertTrue(multiPick.data[ContextKeys.REVIEW_DESTINATIONS]?.containsKey(ReviewDestination.ATOMS) == true)
        multiPick.data[ContextKeys.OPEN_ON_DIFFS_WALL]!!.invoke(multiScope)
        assertEquals(listOf(fileA.path, fileB.path) to "Core > Parsing", wallOpened)

        val singlePick = atomTopicContextPick(project, "Single topic", listOf(fileA), host)!!
        assertTrue(singlePick.candidates.any { it.kind == ContextScopeKind.FILE_DIFF })
        val singleScope = singlePick.candidates.first()
        singlePick.data[ContextKeys.OPEN_ON_CANVAS]!!.invoke(singleScope)
        assertEquals(fileA.path, canvasOpened?.path)
    }

    fun testAtomFileContextPickForDiffAndCode() {
        var wallOpened: Pair<List<String>, String>? = null
        val host =
            AtomsContextHost(
                openOnWall = { files, title -> wallOpened = files.map { it.path } to title },
                reviewDestinations = { mapOf(ReviewDestination.SUMMARIES to {}) },
            )

        val diffPick = atomFileContextPick(project, fileA, host)!!
        assertTrue(diffPick.candidates.any { it.kind == ContextScopeKind.FILE_DIFF })
        assertTrue(ContextKeys.OPEN_ON_DIFFS_WALL in diffPick.data)
        assertFalse(ContextKeys.OPEN_ON_CODE_WALL in diffPick.data)
        diffPick.data[ContextKeys.OPEN_ON_DIFFS_WALL]!!.invoke(diffPick.candidates.first())
        assertEquals(listOf(fileA.path) to diffPick.candidates.first().label, wallOpened)

        val codePick = atomFileContextPick(project, codeFile, host)!!
        assertTrue(codePick.candidates.any { it.kind == ContextScopeKind.FILE })
        assertTrue(ContextKeys.OPEN_ON_CODE_WALL in codePick.data)
        assertFalse(ContextKeys.OPEN_ON_DIFFS_WALL in codePick.data)
        codePick.data[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(codePick.candidates.first())
        assertEquals(listOf(codeFile.path) to codePick.candidates.first().label, wallOpened)
    }

    fun testAtomPartContextPickMapsPatchRowsAndSourceLines() {
        var wallOpened: List<String>? = null
        val host =
            AtomsContextHost(
                openOnWall = { files, _ -> wallOpened = files.map { it.path } },
                reviewDestinations = { mapOf(ReviewDestination.DIFF to {}) },
            )

        val diffDoc = AtomDocument(diffSummaries())
        val diffRows = atomSentenceRows(diffDoc, parseUnit, 0)
        val diffPick = atomPartContextPick(project, fileA, parseUnit, diffRows, host, PatchLineIndex(fileA.patch))!!
        val primaryDiff = diffPick.candidates.first()
        assertEquals(ContextScopeKind.SELECTION, primaryDiff.kind)
        assertEquals(SourceSide.AFTER, primaryDiff.side)
        assertEquals(2..3, primaryDiff.lines)
        assertTrue(primaryDiff.isPatch)
        assertEquals("+c\n+d", primaryDiff.text)
        assertTrue(diffPick.candidates.any { it.kind == ContextScopeKind.HUNK })
        assertTrue(diffPick.candidates.any { it.kind == ContextScopeKind.FILE_DIFF })
        assertTrue(diffPick.data[ContextKeys.REVIEW_DESTINATIONS]?.containsKey(ReviewDestination.DIFF) == true)
        diffPick.data[ContextKeys.OPEN_ON_DIFFS_WALL]!!.invoke(primaryDiff)
        assertEquals(listOf(fileA.path), wallOpened)

        val deletedFile =
            ReviewFile(
                "src/Deleted.kt",
                "/repo/src/Deleted.kt",
                null,
                "deleted",
                "@@ -1,2 +0,0 @@\n-old1\n-old2\n",
                "d1",
                "old1\nold2\n",
                null,
            )
        val deletedUnit = AtomUnit.of(diffAtoms(listOf(deletedFile)))
        val deletedRows = AtomSentenceRows(deletedFile.path, deletedUnit.kind, listOf(2..3), wholeUnit = false, bounds = deletedUnit.rows)
        val deletedPick = atomPartContextPick(project, deletedFile, deletedUnit, deletedRows, host)!!
        assertEquals(SourceSide.BEFORE, deletedPick.candidates.first().side)
        assertEquals(1..2, deletedPick.candidates.first().lines)

        val codeDoc = AtomDocument(codeSummaries())
        val codeRows = atomSentenceRows(codeDoc, codeUnit, 0)
        val codePick = atomPartContextPick(project, codeFile, codeUnit, codeRows, host)!!
        val primaryCode = codePick.candidates.first()
        assertEquals(ContextScopeKind.SELECTION, primaryCode.kind)
        assertEquals(SourceSide.CURRENT, primaryCode.side)
        assertEquals(4..4, primaryCode.lines)
        assertEquals("    return \"hi\"", primaryCode.text)
        assertTrue(codePick.candidates.any { it.kind == ContextScopeKind.FILE })
        codePick.data[ContextKeys.OPEN_ON_CODE_WALL]!!.invoke(primaryCode)
        assertEquals(listOf(codeFile.path), wallOpened)
    }

    fun testAtomsPanelMenusCoverTopicCardsBlocksSentencesSummaryAndPreviewCards() {
        var wallOpened: Pair<List<String>, String>? = null
        var fileOpened: String? = null
        var diffCardShown: String? = null
        val summaryTree = buildSummaryTree(diffFiles)
        val summaryTexts =
            summaryTree.nodes
                .mapNotNull { node ->
                    if (node.kind == SummaryKind.FILE && node.path == fileA.path) node.id to Summary.plain("Parser summary") else null
                }.toMap()
        val revSummaries = ReviewSummaries(summaryTree, summaryTexts)
        val topics = ReviewTopics(diffFiles, mapOf(fileA.path to "Core > Parsing", fileB.path to "Core > Output"))
        val topicTree = buildTopicSummaryTree(topics)
        val topicTexts =
            topicTree.nodes
                .mapNotNull { node ->
                    if (node.identity == "core") node.id to Summary.plain("Core summary") else null
                }.toMap()
        val topicSummaries = ReviewSummaries(topicTree, topicTexts)
        val content = AtomsContent(diffFiles, diffSummaries(), topics, reviewSummaries = revSummaries, topicSummaries = topicSummaries)
        val view = AtomsReadingState()
        val host =
            AtomsContextHost(
                openOnWall = { files, title -> wallOpened = files.map { it.path } to title },
                reviewDestinations = { mapOf(ReviewDestination.ATOMS to {}) },
            )
        val panel =
            AtomsPanel(
                content,
                view,
                AtomsPanelActions(
                    openFile = { fileOpened = it },
                    showDiffCard = { diffCardShown = it },
                    contextHost = host,
                ),
                ReviewVocabulary.DIFF,
                project,
                CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
                nativeViewers = { source -> SourcePreviewViewers.create(source, project) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            val coreItem = panel.outline.nodes.first { it.name == "Core" }
            val topicKey = "${coreItem.level}:${coreItem.identity}"
            val topicMenu = panel.entryMenu(topicKey)!!
            assertEquals(listOf("Context…", "Open on diffs wall"), menuLabels(topicMenu))
            menuItem(topicMenu, "Open on diffs wall").doClick()
            assertEquals(panel.outline.files.map { it.path } to "Core", wallOpened)

            val fileMenu = panel.entryMenu("file:${fileA.path}")!!
            assertEquals(listOf("Context…", "Open diff", "Show diff in tab", "Open on diffs wall"), menuLabels(fileMenu))
            menuItem(fileMenu, "Open diff").doClick()
            assertEquals(fileA.path, fileOpened)
            menuItem(fileMenu, "Show diff in tab").doClick()
            assertEquals(fileA.path, diffCardShown)

            val blockMenu = panel.partEntryMenu(AtomsPanel.partKey(parseUnit, null))!!
            assertEquals(listOf("Context…", "Open diff", "Open on diffs wall"), menuLabels(blockMenu))
            val sentenceMenu = panel.partEntryMenu(AtomsPanel.partKey(parseUnit, 0))!!
            assertEquals(listOf("Context…", "Open diff", "Open on diffs wall"), menuLabels(sentenceMenu))

            // Snippet preview card keeps its part menu on header/chrome.
            val sentencePoint = sentencePoint(panel, parseUnit, 0)
            clickAt(panel, Point2D.Double(sentencePoint.x.toDouble(), sentencePoint.y.toDouble()))
            val snippetCard = findNote(panel) as AtomSourceCard
            assertEquals("part:${AtomsPanel.partKey(parseUnit, 0)}", snippetCard.name)
            assertEquals(listOf("Context…", "Open diff", "Open on diffs wall"), menuLabels(snippetCard.componentPopupMenu!!))

            // Whole-file preview card installs file menu on card chrome while leaving DiffFileEditor's EditorEx intact.
            val parserSectionIndex = (0 until panel.sectionCount).first { panel.sectionPath(it) == fileA.path }
            val fileHeaderX = panel.sectionBounds(parserSectionIndex)!!.x + 40
            val fileHeaderY = panel.sectionBounds(parserSectionIndex)!!.y + 8
            val fileScreen = panel.screenOf(Point2D.Double(fileHeaderX.toDouble(), fileHeaderY.toDouble()))
            clickAt(panel, fileScreen)
            val fileCard = findNote(panel) as AtomSourceCard
            assertEquals("summary:${fileA.path}", fileCard.name)
            assertEquals(
                listOf("Context…", "Open diff", "Show diff in tab", "Open on diffs wall"),
                menuLabels(fileCard.componentPopupMenu!!),
            )
            val diffEditor = descendants(fileCard).filterIsInstance<DiffFileEditor>().single()
            assertNull(diffEditor.componentPopupMenu)
            assertTrue(
                descendants(diffEditor).filterIsInstance<EditorEx>().all {
                    it.component.componentPopupMenu == null &&
                        it.contentComponent.componentPopupMenu == null
                },
            )

            // Topic preview card keeps topic menu on card header/summary while per-file blocks keep file-level menus.
            val topicScreen = panel.railCardOnScreen(topicKey)!!
            clickAt(panel, Point2D.Double(topicScreen.centerX, topicScreen.centerY))
            val topicCard = findNote(panel) as AtomSourceCard
            assertEquals("card-summary:$topicKey", topicCard.name)
            assertEquals(listOf("Context…", "Open on diffs wall"), menuLabels(topicCard.componentPopupMenu!!))
            val perFileBlock = descendants(topicCard).first { it.name == "atom-file-block:${fileA.path}" } as JComponent
            assertEquals(
                listOf("Context…", "Open diff", "Show diff in tab", "Open on diffs wall"),
                menuLabels(perFileBlock.componentPopupMenu!!),
            )
            assertTrue(descendants(topicCard).filterIsInstance<DiffFileEditor>().all { it.componentPopupMenu == null })
        } finally {
            panel.dispose()
        }

        // File Summary mode exposes file menu on the summary body.
        view.setFileTab(fileA.path, AtomFileTab.SUMMARY)
        val summaryPanel =
            AtomsPanel(
                content,
                view,
                AtomsPanelActions(openFile = { fileOpened = it }, showDiffCard = { diffCardShown = it }, contextHost = host),
                ReviewVocabulary.DIFF,
                project,
                CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            val fileSummaryMenu = summaryPanel.partEntryMenu(AtomsPanel.fileSummaryKey(fileA.path))!!
            assertEquals(listOf("Context…", "Open diff", "Show diff in tab", "Open on diffs wall"), menuLabels(fileSummaryMenu))
        } finally {
            summaryPanel.dispose()
        }
    }

    fun testCodeReviewAtomsCardPreservesDiffSourceEditorAndProvidesCodeWallMenu() {
        var wallOpened: Pair<List<String>, String>? = null
        val content = AtomsContent(listOf(codeFile), codeSummaries(), ReviewTopics(listOf(codeFile)))
        val panel =
            AtomsPanel(
                content,
                AtomsReadingState(),
                AtomsPanelActions(
                    contextHost = AtomsContextHost(openOnWall = { files, title -> wallOpened = files.map { it.path } to title }),
                ),
                ReviewVocabulary.CODE,
                project,
                CameraMemory().apply { camera = DocumentCamera(1.0, 0.0, 0.0) },
                nativeViewers = { source -> SourcePreviewViewers.create(source, project) },
            ).apply {
                animated = false
                setSize(2600, 1400)
                paintOnce(this)
            }
        try {
            val fileMenu = panel.entryMenu("file:${codeFile.path}")!!
            assertEquals(listOf("Context…", "Open file", "Open on code wall"), menuLabels(fileMenu))
            menuItem(fileMenu, "Open on code wall").doClick()
            assertEquals(listOf(codeFile.path) to "Greet.kt", wallOpened)

            val fileHeaderX = panel.sectionBounds(0)!!.x + 40
            val fileHeaderY = panel.sectionBounds(0)!!.y + 8
            val fileScreen = panel.screenOf(Point2D.Double(fileHeaderX.toDouble(), fileHeaderY.toDouble()))
            clickAt(panel, fileScreen)
            val fileCard = findNote(panel) as AtomSourceCard
            val sourceEditor = descendants(fileCard).filterIsInstance<DiffSourceEditor>().single()
            assertNull(sourceEditor.componentPopupMenu)
            assertNull(sourceEditor.editor.contentComponent.componentPopupMenu)
        } finally {
            panel.dispose()
        }
    }

    private fun sentencePoint(
        panel: AtomsPanel,
        unit: AtomUnit,
        segment: Int?,
    ): Point {
        val index = (0 until panel.sectionCount).first { panel.sectionPath(it) == unit.path }
        val section = panel.sectionBounds(index)!!
        val wall = panel.sectionView(index) as AtomWallBody
        val block = wall.blocks.first { it.entry.unit.id == unit.id }
        val item = block.items.first { it.segment == segment }
        val screen =
            panel.screenOf(
                Point2D.Double(
                    section.x + 1 + wall.textLeft + 4.0,
                    panel.sectionBodyTop(index)!! + (item.top + item.bottom) / 2.0,
                ),
            )
        return Point(screen.x.toInt(), screen.y.toInt())
    }

    private fun paintOnce(component: JComponent) {
        val image = UIUtil.createImage(component, component.width, component.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            component.paint(g)
        } finally {
            g.dispose()
        }
    }

    private fun findNote(panel: AtomsPanel): JComponent? =
        panel.components.filterIsInstance<JComponent>().firstOrNull { it is AtomSourceCard }

    private fun descendants(root: Component): List<Component> =
        buildList {
            add(root)
            if (root is Container) {
                root.components.forEach { addAll(descendants(it)) }
            }
        }

    private fun menuLabels(menu: JPopupMenu): List<String> = menu.components.filterIsInstance<JMenuItem>().map { it.text }

    private fun menuItem(
        menu: JPopupMenu,
        label: String,
    ): JMenuItem = menu.components.filterIsInstance<JMenuItem>().first { it.text == label }
}
