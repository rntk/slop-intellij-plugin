package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import dev.insight.callgraph.ProgressiveSchematic
import dev.insight.canvas.SymbolSummaryCache
import dev.insight.canvas.summarySource
import dev.insight.codereview.CodePagePrompts
import dev.insight.codereview.codeStructure
import dev.insight.context.ContextSummaryActions
import dev.insight.core.ProjectPaths
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.model.CodeFile
import dev.insight.model.ReviewSource
import dev.insight.model.SummaryKind
import dev.insight.prompts.Prompts
import dev.insight.review.CanvasTabKey
import dev.insight.review.ChartPathSearch
import dev.insight.review.ChartSearchResult
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewVocabulary
import dev.insight.review.SourceOutlines
import dev.insight.review.SourceStructure
import dev.insight.review.Summary
import dev.insight.review.buildSummaryTree
import dev.insight.testing.runBlockingWithTimeout
import dev.insight.testing.selfAndDescendants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import java.awt.Container
import java.awt.image.BufferedImage
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JToggleButton
import javax.swing.SwingUtilities
import javax.swing.text.StyleConstants

class LineChartViewTest : BasePlatformTestCase() {
    fun testALongSearchStatusKeepsTheSearchToolbarInsideTheCard() {
        val file = CodeFile("src/a.kt", "/repo/src/a.kt", "one\n")
        val scope = CoroutineScope(SupervisorJob())
        val builder = ChartsCanvasCard(ReviewVocabulary.CODE, {}, {}, search = ChartSearchActions(scope) { error("Unused") })
        try {
            builder.view.linesPath = "src"
            builder.view.searchStatus = "The search failed. ${"Long message. ".repeat(20)}"
            val card = builder.card(ChartsCard(ReviewSummaries(buildSummaryTree(listOf(file)))))
            card.setSize(JBUI.scale(860), JBUI.scale(740))
            val components = selfAndDescendants(card)
            components.filterIsInstance<Container>().forEach { it.doLayout() }

            fun bounds(name: String) =
                components.single { it.name == name }.let {
                    SwingUtilities.convertRectangle(it.parent, it.bounds, card)
                }

            val tabs = bounds("charts-lines-metric-tabs")
            val toolbar = listOf("charts-search-field", "charts-search-send").map(::bounds)
            assertTrue(toolbar.all { it.width > 0 && it.x >= 0 && it.maxX <= card.width && it.maxY <= tabs.y })
        } finally {
            builder.dispose()
            scope.cancel()
        }
    }

    fun testChartPreviewActionsSelectFileAndDirectory() {
        val files = listOf("src/a.kt", "readme.md").map { CodeFile(it, "/repo/$it", "one\ntwo") }
        val canvas = NoteCanvas({}, {}, project = project, vocabulary = ReviewVocabulary.CODE)

        fun toggle(
            kind: String,
            path: String,
        ) = selfAndDescendants(canvas)
            .filterIsInstance<JToggleButton>()
            .single { it.name == "charts-lines-$kind-toggle:$path" }
        try {
            canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            toggle("circles", "src").doClick()
            assertEquals(LineChartPreview("src", LineChartPreviewKind.CIRCLES), canvas.chartsView.linesPreview)
            assertTrue(toggle("circles", "src").isSelected)
            toggle("radar", "readme.md").doClick()
            assertEquals(LineChartPreview("readme.md", LineChartPreviewKind.RADAR), canvas.chartsView.linesPreview)
            assertTrue(toggle("radar", "readme.md").isSelected)
            assertFalse(toggle("circles", "src").isSelected)
            toggle("radar", "readme.md").doClick()
            assertNull(canvas.chartsView.linesPreview)
        } finally {
            canvas.dispose()
        }
    }

    fun testCodeAndDiffRowsCountsAndBreadcrumbsOfferContextPicker() {
        for (vocabulary in listOf(ReviewVocabulary.CODE, ReviewVocabulary.DIFF)) {
            val files =
                listOf("src/a.kt", "src/nested/b.kt", "readme.md").map { path ->
                    if (vocabulary == ReviewVocabulary.CODE) {
                        CodeFile(path, "/repo/$path", "captured source")
                    } else {
                        dev.insight.model.ReviewFile(
                            path,
                            "/repo/$path",
                            null,
                            "modified",
                            "@@ -1 +1 @@\n-old\n+new",
                            path,
                        )
                    }
                }
            val canvas = NoteCanvas({}, {}, project = project, vocabulary = vocabulary)

            fun component(name: String) = selfAndDescendants(canvas).filterIsInstance<JComponent>().single { it.name == name }

            fun assertContextMenu(component: JComponent) {
                val menu = component.componentPopupMenu
                assertNotNull(menu)
                assertEquals(listOf("Context…"), menu.components.filterIsInstance<JMenuItem>().map { it.text })
            }
            try {
                canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)))))
                assertContextMenu(component("charts-lines-entry:readme.md"))
                assertContextMenu(component("charts-lines-count:readme.md"))
                assertContextMenu(component("charts-lines-entry:src"))
                assertContextMenu(component("charts-lines-crumb:"))
                (component("charts-lines-entry:src") as ActionLink).doClick()
                assertContextMenu(component("charts-lines-entry:src/a.kt"))
                assertContextMenu(component("charts-lines-crumb:"))
                assertContextMenu(component("charts-lines-crumb:src"))
            } finally {
                canvas.dispose()
            }
        }
    }

    fun testDrillDownBreadcrumbsFileOpeningAndChartSwitchRetainDirectory() {
        val files = listOf("src/a.kt", "src/nested/b.kt", "readme.md").map { CodeFile(it, "/repo/$it", "one\ntwo\n") }
        val opened = mutableListOf<String>()
        val canvas = NoteCanvas({ opened += it }, {}, vocabulary = ReviewVocabulary.CODE).apply { setSize(1600, 900) }

        fun components() = selfAndDescendants(canvas)

        fun entries() = components().filterIsInstance<ActionLink>().filter { it.name?.startsWith("charts-lines-entry:") == true }

        fun click(name: String) = components().filterIsInstance<ActionLink>().single { it.name == name }.doClick()

        try {
            val pages = setOf(CanvasTabKey.ChartLines, CanvasTabKey.ChartRadar)
            canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)), pages = pages)))
            assertEquals(listOf("charts-lines-entry:src", "charts-lines-entry:readme.md"), entries().map { it.name })
            click("charts-lines-entry:src")
            assertEquals(listOf("charts-lines-entry:src/a.kt", "charts-lines-entry:src/nested"), entries().map { it.name })
            assertEquals("4 lines · 2 files", components().filterIsInstance<JLabel>().single { it.name == "charts-lines-total" }.text)
            click("charts-lines-entry:src/nested")
            click("charts-lines-entry:src/nested/b.kt")
            assertEquals(listOf("src/nested/b.kt"), opened)
            canvas.selectPage(CanvasTabKey.ChartRadar)
            assertEquals(1, components().filterIsInstance<RadarChartPanel>().size)
            canvas.selectPage(CanvasTabKey.ChartLines)
            assertEquals(
                "src/nested",
                components()
                    .filterIsInstance<LineChartPanel>()
                    .single()
                    .directory.path,
            )
            click("charts-lines-crumb:src")
            val panel =
                components().filterIsInstance<LineChartPanel>().single().apply {
                    setSize(900, 400)
                    doLayout()
                }
            val image = BufferedImage(900, 400, BufferedImage.TYPE_INT_ARGB)
            image.createGraphics().also { panel.paint(it) }.dispose()
            click("charts-lines-crumb:")
            assertEquals(2, entries().size)
        } finally {
            canvas.dispose()
        }
    }

    fun testMetricTabSwitchUpdatesTheChartAndKeepsDirectoryNavigation() {
        val path = "src/a.kt"
        val files =
            listOf(path, "readme.md").map {
                dev.insight.model.ReviewFile(it, "/repo/$it", null, "modified", "@@ -1 +1,2 @@\n-old\n+new\n+extra", it)
            }
        val opened = mutableListOf<String>()
        val canvas = NoteCanvas({ opened += it }, {}, vocabulary = ReviewVocabulary.DIFF)

        fun components() = selfAndDescendants(canvas)

        fun click(name: String) = components().filterIsInstance<ActionLink>().single { it.name == name }.doClick()

        fun label(name: String) = components().filterIsInstance<JLabel>().single { it.name == name }.text
        try {
            canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            click("charts-lines-entry:src")
            components().filterIsInstance<JToggleButton>().single { it.name == "charts-lines-radar-toggle:$path" }.doClick()
            assertEquals("2 added lines · 1 file", label("charts-lines-total"))

            val tabs = components().filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }
            tabs.selectedIndex = 1
            assertEquals("1 removed line · 1 file", label("charts-lines-total"))
            assertEquals("$path · Removed lines", label("charts-lines-chart-preview-title"))
            assertNotNull(components().filterIsInstance<RadarChartPanel>().singleOrNull())
            click("charts-lines-entry:$path")
            assertEquals(listOf(path), opened)
        } finally {
            canvas.dispose()
        }
    }

    fun testToggleShowsAndHidesFileAndDirectoryPreviewAndDisposesViewers() {
        for (vocabulary in listOf(ReviewVocabulary.CODE, ReviewVocabulary.DIFF)) {
            val files =
                listOf("src/a.kt", "src/nested/b.kt", "readme.md").map { path ->
                    if (vocabulary == ReviewVocabulary.CODE) {
                        CodeFile(path, "/repo/$path", "val file = \"$path\"\n")
                    } else {
                        dev.insight.model.ReviewFile(
                            path,
                            "/repo/$path",
                            null,
                            "modified",
                            "@@ -1 +1 @@\n-old\n+new\n",
                            path,
                        )
                    }
                }
            val canvas = NoteCanvas({}, {}, project = project, vocabulary = vocabulary).apply { setSize(1600, 900) }

            fun all() = selfAndDescendants(canvas)

            fun previewPanel() = all().filterIsInstance<HierarchyPreviewPanel>().single()

            fun toggle(path: String) = all().filterIsInstance<JToggleButton>().single { it.name == "charts-lines-toggle:$path" }

            fun previewPaths() = previewedPaths(selfAndDescendants(previewPanel()))

            fun viewers() = previewViewers(selfAndDescendants(previewPanel()))
            try {
                canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)))))
                assertTrue(previewPaths().isEmpty())
                assertFalse(toggle("readme.md").isSelected)

                toggle("readme.md").doClick()
                assertTrue(toggle("readme.md").isSelected)
                assertEquals(listOf("readme.md"), previewPaths())
                val firstViewer = viewers().single()
                assertFalse(isViewerDisposed(firstViewer))

                toggle("src").doClick()
                assertTrue(isViewerDisposed(firstViewer))
                assertFalse(toggle("readme.md").isSelected)
                assertTrue(toggle("src").isSelected)
                assertEquals(listOf("src/nested/b.kt", "src/a.kt"), previewPaths())
                val dirViewers = viewers()
                assertEquals(2, dirViewers.size)

                // Drilling into the active directory retains its preview.
                all().filterIsInstance<ActionLink>().single { it.name == "charts-lines-entry:src" }.doClick()
                assertEquals(listOf("src/nested/b.kt", "src/a.kt"), previewPaths())

                all().filterIsInstance<ActionLink>().single { it.name == "charts-lines-crumb:" }.doClick()
                val activeDirViewers = viewers()
                assertEquals(2, activeDirViewers.size)
                toggle("src").doClick()
                assertTrue(activeDirViewers.all(::isViewerDisposed))
                assertFalse(toggle("src").isSelected)
                assertTrue(previewPaths().isEmpty())
            } finally {
                canvas.dispose()
            }
        }
    }

    fun testSummaryToggleSwitchesTheRightColumnAndShowsNewlyAvailableSummaries() {
        for (vocabulary in listOf(ReviewVocabulary.CODE, ReviewVocabulary.DIFF)) {
            val path = "src/a.kt"
            val files =
                listOf(path, "src/b.kt", "readme.md").map {
                    if (vocabulary == ReviewVocabulary.CODE) {
                        CodeFile(it, "/repo/$it", "val captured = 1")
                    } else {
                        dev.insight.model.ReviewFile(it, "/repo/$it", null, "modified", "@@ -1 +1 @@\n-old\n+captured", it)
                    }
                }
            val tree = buildSummaryTree(files)
            val directory = tree.nodes.single { it.path == "src" }
            val file = tree.nodes.single { it.path == path }
            val requested = mutableListOf<Pair<String, SummaryKind>>()
            val actions =
                ContextSummaryActions({ _, _ -> true }, { target, kind ->
                    requested += target to kind
                    true
                })
            val canvas =
                NoteCanvas(
                    {},
                    {},
                    project = project,
                    vocabulary = vocabulary,
                    summaryActions = SummaryCanvasActions(contextSummaryActions = actions),
                )

            fun toggle(name: String) = selfAndDescendants(canvas).filterIsInstance<JToggleButton>().single { it.name == name }

            fun summary() =
                selfAndDescendants(canvas).filterIsInstance<WrappedSummaryText>().singleOrNull { it.name == "charts-lines-summary-text" }

            fun generate() =
                selfAndDescendants(canvas).filterIsInstance<JButton>().singleOrNull {
                    it.name ==
                        "charts-lines-generate-summary"
                }

            fun tagsCloud() = selfAndDescendants(canvas).filterIsInstance<JCheckBox>().single { it.name == "charts-lines-tags-cloud" }

            fun firstWordSize(): Int =
                summary()!!.styledDocument.let { doc ->
                    StyleConstants.getFontSize(doc.getCharacterElement(0).attributes)
                }
            try {
                val empty = ChartsCard(ReviewSummaries(tree))
                canvas.showNotes(CanvasState(emptyList(), charts = empty))
                toggle("charts-lines-summary-toggle:src").doClick()
                assertEquals("No summary available yet.", summary()?.text)
                assertTrue(toggle("charts-lines-summary-toggle:src").isSelected)
                generate()!!.doClick()
                assertEquals(listOf("src" to SummaryKind.DIRECTORY), requested)
                canvas.updateCharts(ChartsCard(empty.summaries, pendingEntries = setOf(directory.id)))
                assertEquals("Summarizing…", generate()?.text)
                assertFalse(generate()!!.isEnabled)

                val directorySummaries = mapOf(directory.id to Summary.plain("Directory overview."))
                canvas.updateCharts(ChartsCard(ReviewSummaries(tree, directorySummaries)))
                assertEquals("Directory overview.", summary()?.text)
                assertNull(generate())
                toggle("charts-lines-toggle:src").doClick()
                assertNull(summary())
                assertTrue(toggle("charts-lines-toggle:src").isSelected)
                assertFalse(toggle("charts-lines-summary-toggle:src").isSelected)
                assertTrue(selfAndDescendants(canvas).any { it.name == "hierarchy-preview:$path" })

                selfAndDescendants(canvas).filterIsInstance<ActionLink>().single { it.name == "charts-lines-entry:src" }.doClick()
                toggle("charts-lines-summary-toggle:$path").doClick()
                generate()!!.doClick()
                assertEquals(listOf("src" to SummaryKind.DIRECTORY, path to SummaryKind.FILE), requested)
                canvas.updateCharts(
                    ChartsCard(
                        ReviewSummaries(
                            tree,
                            directorySummaries +
                                (file.id to Summary.plain("Captured source overview.")),
                        ),
                    ),
                )
                assertEquals("Captured source overview.", summary()?.text)
                val plainSize = firstWordSize()
                tagsCloud().doClick()
                assertTrue(firstWordSize() > plainSize)
                assertEquals("Captured source overview.", summary()?.text)
                assertFalse(selfAndDescendants(canvas).any { it.name == "hierarchy-preview:$path" })
                toggle("charts-lines-summary-toggle:$path").doClick()
                assertNull(summary())
                toggle("charts-lines-summary-toggle:$path").doClick()
                assertTrue(tagsCloud().isSelected)
            } finally {
                canvas.dispose()
            }
        }
    }

    fun testFoldingCursorKeyboardAndDividerSurviveRebuilds() {
        val files =
            listOf("src/a.kt", "src/nested/b.kt", "readme.md").map {
                CodeFile(
                    it,
                    "/repo/$it",
                    if (it ==
                        "src/nested/b.kt"
                    ) {
                        "one"
                    } else {
                        "one\ntwo\n"
                    },
                )
            }
        val opened = mutableListOf<String>()
        val canvas = NoteCanvas({ opened += it }, {}, project = project, vocabulary = ReviewVocabulary.CODE).apply { setSize(1600, 900) }

        fun all() = selfAndDescendants(canvas)

        fun panel() = all().filterIsInstance<LineChartPanel>().single()

        fun rows() = all().mapNotNull { it.name?.takeIf { n -> n.startsWith("charts-lines-row:") }?.removePrefix("charts-lines-row:") }

        fun key(id: String) = panel().let { it.actionMap.get(id).actionPerformed(java.awt.event.ActionEvent(it, 0, id)) }

        fun fold(path: String) = all().filterIsInstance<JLabel>().single { it.name == "charts-lines-fold:$path" }

        fun split() = all().filterIsInstance<dev.insight.ui.FirstSizeSplitter>().single { it.name == "hierarchy-preview-split" }
        try {
            canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            assertEquals(listOf("src", "readme.md"), rows())
            assertEquals("src", panel().cursorPath)
            assertTrue(all().none { it.name == "charts-lines-fold:readme.md" })

            // Clicking the chevron unfolds in place; the number column keeps its width for nested rows.
            fold("src").mouseListeners.forEach {
                it.mouseClicked(
                    java.awt.event.MouseEvent(
                        fold("src"),
                        0,
                        0,
                        0,
                        1,
                        1,
                        1,
                        false,
                        java.awt.event.MouseEvent.BUTTON1,
                    ),
                )
            }
            assertEquals(listOf("src", "src/a.kt", "src/nested", "readme.md"), rows())
            assertEquals(setOf("src"), canvas.chartsView.linesExpanded)
            assertSame(AllIcons.General.ChevronDown, fold("src").icon)

            key("charts-lines-unfold")
            assertEquals("src/a.kt", panel().cursorPath)
            key("charts-lines-down")
            assertEquals("src/nested", panel().cursorPath)
            key("charts-lines-unfold")
            assertEquals(listOf("src", "src/a.kt", "src/nested", "src/nested/b.kt", "readme.md"), rows())
            key("charts-lines-down")
            assertEquals("src/nested/b.kt", panel().cursorPath)
            key("charts-lines-activate")
            assertEquals(listOf("src/nested/b.kt"), opened)
            key("charts-lines-fold")
            assertEquals("src/nested", panel().cursorPath)
            key("charts-lines-fold")
            assertEquals(listOf("src", "src/a.kt", "src/nested", "readme.md"), rows())

            // A moved divider, the cursor, and the folds survive a rebuild such as toggling a preview.
            split().apply {
                setSize(1400, 600)
                firstSize = 333
            }
            assertEquals(333, canvas.chartsView.linesDivider)
            key("charts-lines-preview")
            assertEquals(LineChartPreview("src/nested", LineChartPreviewKind.SOURCE), canvas.chartsView.linesPreview)
            assertEquals(333, split().firstSize)
            assertEquals("src/nested", panel().cursorPath)
            assertEquals(listOf("src", "src/a.kt", "src/nested", "readme.md"), rows())

            // Enter explores a directory; going back up keeps the directory just left current.
            key("charts-lines-activate")
            assertEquals("src/nested", panel().directory.path)
            assertEquals(listOf("src/nested/b.kt"), rows())
            key("charts-lines-parent")
            assertEquals("src", panel().directory.path)
            assertEquals("src/nested", panel().cursorPath)
            key("charts-lines-fold")
            assertEquals("", panel().directory.path)
            assertEquals("src", panel().cursorPath)
            assertEquals(333, split().firstSize)
        } finally {
            canvas.dispose()
        }
    }

    fun testLensTabsAndFilesUnfoldIntoDeclarationsThatPreviewAndOpenAtTheirLine() {
        val text = "class Worker {\n    const val LIMIT = 1\n    fun run() {\n        work()\n    }\n}\n"
        val run =
            dev.insight.review.OutlineDeclaration(
                dev.insight.model.RadarSymbolKind.FUNCTION,
                "run",
                3..5,
                30,
                dev.insight.model.RadarSymbols(mapOf(dev.insight.model.RadarSymbolKind.FUNCTION to 1)),
            )
        val worker =
            dev.insight.review.OutlineDeclaration(
                dev.insight.model.RadarSymbolKind.CLASS,
                "Worker",
                1..6,
                70,
                dev.insight.model.RadarSymbols(
                    mapOf(
                        dev.insight.model.RadarSymbolKind.CLASS to 1,
                        dev.insight.model.RadarSymbolKind.FUNCTION to 1,
                    ),
                ),
                listOf(run),
            )
        val counts =
            dev.insight.model.RadarSymbols(
                mapOf(
                    dev.insight.model.RadarSymbolKind.CLASS to 1,
                    dev.insight.model.RadarSymbolKind.FUNCTION to 1,
                    dev.insight.model.RadarSymbolKind.COMMENT to 0,
                ),
            )
        val files = listOf(CodeFile("a.kt", "/repo/a.kt", text, symbolCounts = counts), CodeFile("notes.md", "/repo/notes.md", "x"))
        var pending: (() -> Unit)? = null
        val outlines =
            object : dev.insight.review.SourceOutlines {
                var ready = false

                override fun cached(file: dev.insight.model.ReviewSource) =
                    if (ready && file.path == "a.kt") dev.insight.review.SourceOutline(listOf(worker)) else null

                override fun load(
                    file: dev.insight.model.ReviewSource,
                    done: () -> Unit,
                ) {
                    pending = {
                        ready = true
                        done()
                    }
                }
            }
        val openedAt = mutableListOf<Pair<String, Int?>>()
        val canvas =
            NoteCanvas(
                {},
                {},
                project = project,
                vocabulary = ReviewVocabulary.CODE,
                sourceActions = SourceCanvasActions(openFileAt = { path, line -> openedAt += path to line }, outlines = outlines),
            )

        fun all() = selfAndDescendants(canvas)

        fun panel() = all().filterIsInstance<LineChartPanel>().single()

        fun rows() = all().mapNotNull { it.name?.takeIf { n -> n.startsWith("charts-lines-row:") }?.removePrefix("charts-lines-row:") }

        fun key(id: String) = panel().let { it.actionMap.get(id).actionPerformed(java.awt.event.ActionEvent(it, 0, id)) }

        fun tabs() = all().filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }
        try {
            canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            assertEquals(
                listOf("Lines of code", "Size", "Items", "Classes", "Functions"),
                (0 until tabs().tabCount).map { tabs().getTitleAt(it) },
            )
            (0 until tabs().tabCount).forEach { assertNull(tabs().getTabComponentAt(it)) }
            assertEquals(listOf("a.kt", "notes.md"), rows())
            assertTrue(all().none { it.name == "charts-lines-fold:notes.md" })

            key("charts-lines-unfold")
            assertEquals(listOf("a.kt", "a.kt#…", "notes.md"), rows())
            pending!!.invoke()
            assertEquals(listOf("a.kt", "a.kt#0", "notes.md"), rows())
            assertEquals("a.kt", panel().cursorPath)
            key("charts-lines-unfold")
            key("charts-lines-unfold")
            assertEquals(listOf("a.kt", "a.kt#0", "a.kt#0/0", "notes.md"), rows())
            key("charts-lines-down")
            assertEquals("a.kt#0/0", panel().cursorPath)
            assertTrue(all().none { it.name == "charts-lines-summary-toggle:a.kt#0/0" })
            val link = all().filterIsInstance<ActionLink>().single { it.name == "charts-lines-entry:a.kt#0/0" }
            assertEquals(
                "Context…",
                link.componentPopupMenu.components
                    .filterIsInstance<JMenuItem>()
                    .single()
                    .text,
            )

            // The preview shows only the declaration's lines; Enter opens the file at its first line.
            key("charts-lines-preview")
            assertEquals(
                listOf("hierarchy-preview:a.kt:3"),
                all().mapNotNull {
                    it.name?.takeIf { n ->
                        n.startsWith("hierarchy-preview:")
                    }
                },
            )
            key("charts-lines-activate")
            assertEquals(listOf("a.kt" to 3), openedAt)

            // A lens keeps the unfolded declarations and hides files without its kind.
            tabs().selectedIndex = 3
            assertEquals("1 class · 2 files", all().filterIsInstance<JLabel>().single { it.name == "charts-lines-total" }.text)
            assertEquals(listOf("a.kt", "a.kt#0"), rows())
        } finally {
            canvas.dispose()
        }
    }

    fun testCompletedSearchAddsATabWithoutSelectingIt() {
        val files = listOf("src/ui/a.kt", "readme.md").map { CodeFile(it, "/repo/$it", "one\ntwo\n") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val canvas =
            NoteCanvas(
                {},
                {},
                vocabulary = ReviewVocabulary.CODE,
                summaryActions =
                    SummaryCanvasActions(
                        chartSearch =
                            ChartSearchActions(scope) {
                                {
                                    ChartPathSearch(
                                        { Completion("""{"paths": ["src/ui/a.kt"]}""") },
                                        emptyList(),
                                        CodePagePrompts.CHART_SEARCH,
                                        Prompts.BUNDLED,
                                    )
                                }
                            },
                    ),
            ).apply { setSize(1600, 900) }

        fun components() = selfAndDescendants(canvas)

        fun tabs() = components().filterIsInstance<JBTabbedPane>().single { it.name == "charts-lines-metric-tabs" }

        fun selectedTitle() = tabs().let { it.getTitleAt(it.selectedIndex) }
        try {
            canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(files)))))
            tabs().selectedIndex = 1
            val initialTitle = selectedTitle()
            val initialTabCount = tabs().tabCount
            val field = components().filterIsInstance<JBTextField>().single { it.name == "charts-search-field" }
            field.text = "user interface"
            components().filterIsInstance<JButton>().single { it.name == "charts-search-send" }.doClick()
            PlatformTestUtil.waitWithEventsDispatching("Search tab appears", { tabs().tabCount > initialTabCount }, 30)

            assertEquals(initialTabCount + 1, tabs().tabCount)
            assertEquals("Search: user interface", tabs().getTitleAt(initialTabCount))
            assertEquals(initialTitle, selectedTitle())
        } finally {
            scope.cancel()
            canvas.dispose()
        }
    }

    fun testSearchRejectsAnOldRevisionWhileChartsAreHidden() {
        val file = CodeFile("src/a.kt", "/repo/src/a.kt", "one\ntwo\n")
        val charts = ChartsCard(ReviewSummaries(buildSummaryTree(listOf(file))), revision = 1)
        val response = CompletableDeferred<Completion>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var visible = true
        val canvas =
            NoteCanvas(
                {},
                {},
                vocabulary = ReviewVocabulary.CODE,
                summaryActions =
                    SummaryCanvasActions(
                        chartSearch =
                            ChartSearchActions(scope) {
                                { ChartPathSearch({ response.await() }, emptyList(), CodePagePrompts.CHART_SEARCH, Prompts.BUNDLED) }
                            },
                    ),
            ).apply { isPageVisible = { visible } }
        try {
            canvas.chartsView.searchResult = ChartSearchResult("previous", listOf(file.path), setOf(file.path), charts.revision)
            canvas.showNotes(CanvasState(charts = charts))
            val components = selfAndDescendants(canvas)
            components.filterIsInstance<JBTextField>().single { it.name == "charts-search-field" }.text = "handlers"
            components.filterIsInstance<JButton>().single { it.name == "charts-search-send" }.doClick()
            assertTrue(canvas.chartsView.searchRunning)

            visible = false
            canvas.showNotes(CanvasState(charts = charts.copy(revision = 2)))
            response.complete(Completion("""{"paths": ["src/a.kt"]}"""))
            PlatformTestUtil.waitWithEventsDispatching("Search finishes", { !canvas.chartsView.searchRunning }, 30)
            assertNull(canvas.chartsView.searchResult)

            visible = true
            canvas.selectPage(CanvasTabKey.ChartLines)
            assertEquals("The review changed during the search. Send again to search the current files.", canvas.chartsView.searchStatus)
        } finally {
            scope.cancel()
            canvas.dispose()
        }
    }

    fun testSymbolSummariesAreSharedWithCanvasAndUseExactCapturedSource() {
        val text = "fun first() = 1; fun second() = 2"
        val psi = myFixture.configureByText("ChartSymbols.kt", text)
        val virtualFile = psi.virtualFile
        val path = virtualFile.name
        val canvasPath = ProjectPaths.relative(project, virtualFile.path)
        val structure =
            ReadAction.compute<SourceStructure, Throwable> {
                checkNotNull(codeStructure(project, path, psi.fileType, text))
            }
        val file = CodeFile(path, virtualFile.path, text, symbolCounts = structure.symbols)
        val cache = project.service<SymbolSummaryCache>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val requests = mutableListOf<CompletionRequest>()
        val outlines =
            object : SourceOutlines {
                override fun cached(file: ReviewSource) = structure.outline

                override fun load(
                    file: ReviewSource,
                    done: () -> Unit,
                ) = done()
            }
        val canvas =
            NoteCanvas(
                {},
                {},
                project = project,
                vocabulary = ReviewVocabulary.CODE,
                sourceActions = SourceCanvasActions(outlines = outlines),
                summaryActions =
                    SummaryCanvasActions(
                        symbolSummaries =
                            SymbolSummaryActions(scope, cache) {
                                { request ->
                                    requests += request
                                    Completion("Returns two.")
                                }
                            },
                    ),
            )

        fun summary() =
            selfAndDescendants(canvas)
                .filterIsInstance<WrappedSummaryText>()
                .singleOrNull {
                    it.name == "charts-lines-summary-text"
                }?.text

        fun toggle(index: Int) =
            selfAndDescendants(canvas)
                .filterIsInstance<JToggleButton>()
                .single { it.name == "charts-lines-summary-toggle:$path#$index" }
                .doClick()
        val canvasSources =
            scope.async(Dispatchers.IO) {
                val exploration = checkNotNull(ProgressiveSchematic.open(project, virtualFile))
                exploration.fileDeclarations(virtualFile)
                exploration.result.graph.nodes
                    .filter { it.name.substringBefore('(') in setOf("first", "second") }
                    .associate { node ->
                        val schematic = checkNotNull(exploration.schematic(node.id, whole = true))
                        val source = checkNotNull(schematic.summarySpan?.summarySource(canvasPath, schematic.lines.joinToString("\n")))
                        node.name.substringBefore('(') to source
                    }.also {
                        cache.summarize(it.getValue("first"), { { Completion("Returns one.") } })
                    }
            }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Load canvas declarations", { canvasSources.isCompleted }, 30)
            val sources = runBlockingWithTimeout { canvasSources.await() }
            canvas.showNotes(CanvasState(emptyList(), charts = ChartsCard(ReviewSummaries(buildSummaryTree(listOf(file))))))
            selfAndDescendants(canvas).filterIsInstance<LineChartPanel>().single().toggleExpanded(path)

            toggle(0)
            assertEquals("Returns one.", summary())
            toggle(1)
            PlatformTestUtil.waitWithEventsDispatching("Load symbol summary from cache", { summary() == "No summary available yet." }, 30)
            selfAndDescendants(canvas).filterIsInstance<JButton>().single { it.name == "charts-lines-generate-symbol-summary" }.doClick()
            PlatformTestUtil.waitWithEventsDispatching("Generate chart symbol summary", { summary() == "Returns two." }, 30)
            val prompt =
                requests
                    .single()
                    .messages
                    .last()
                    .content
            assertTrue(prompt, prompt.contains("1: fun second() = 2"))
            assertFalse(prompt, prompt.contains("first()"))
            assertEquals("Returns two.", cache.peek(sources.getValue("second").key))
            assertNull(cache.peek(sources.getValue("second").copy(text = "fun second() = 3").key))
            assertTrue(selfAndDescendants(canvas).any { it.name == "charts-lines-summary-toggle:$path" })
        } finally {
            scope.cancel()
            canvas.dispose()
        }
    }
}
