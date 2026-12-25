package dev.insight.review.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.impl.ApplicationImpl
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.codereview.CodeReviewWorkspace
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.context.ContextActionRegistry
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextRequest
import dev.insight.context.ContextScopeKind
import dev.insight.context.ReportSelectionActions
import dev.insight.context.ReviewDestination
import dev.insight.context.buildContextPicker
import dev.insight.diff.DiffReviewWorkspace
import dev.insight.diff.ReviewSnapshot
import dev.insight.linkedtext.ProjectReportFiles
import dev.insight.linkedtext.ProjectReportSnapshot
import dev.insight.linkedtext.ReportTargetKind
import dev.insight.linkedtext.ReportTextSelection
import dev.insight.linkedtext.openReportFile
import dev.insight.linkedtext.openReportFileAsync
import dev.insight.linkedtext.reportLinksIn
import dev.insight.model.ReviewFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.SummaryNode
import dev.insight.testing.pageDescendants
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.awt.Container
import java.awt.Dimension
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.JEditorPane
import javax.swing.JLabel
import javax.swing.JScrollPane
import javax.swing.KeyStroke

@Suppress("ktlint:standard:function-naming")
class ReportViewerPlatformTest : FileEditorManagerTestCase() {
    private val sampleJava =
        """
        package demo;

        public class Widget {
            public int compute(int x) {
                int doubled = x * 2;
                int result = doubled + 1;
                return result;
            }
        }
        """.trimIndent() + "\n"

    private val reportMarkdown =
        """
        # Audit Report

        - Check `src/demo/Widget.java:L4-L7` (`compute`).
          - Detail at `L5-L6`.
        - Directory `src/demo/`.
        """.trimIndent() + "\n"

    fun `test report snapshots share one project index until files change`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)
        myFixture.addFileToProject("reports/audit.md", reportMarkdown)
        val files = project.service<ProjectReportFiles>()

        fun load(block: suspend () -> ProjectReportSnapshot): ProjectReportSnapshot =
            PlatformTestUtil.waitForFuture(
                ApplicationManager.getApplication().executeOnPooledThread<ProjectReportSnapshot> { runBlocking { block() } },
                10_000,
            )

        val base = load { files.snapshot() }
        assertSame(base, load { files.snapshot() })
        assertSame("An unchanged project keeps its index even when collected again", base, load { files.snapshot(fresh = true) })

        val gone = codeFile("docs/Gone.md", "# Gone\n")
        val scoped = load { files.snapshotFor(listOf(gone), "reports") }
        assertSame(base, scoped.base)
        assertEquals(setOf("docs/Gone.md"), scoped.index.reviewScopeFiles.toSet())
        assertTrue("docs/Gone.md" in scoped.reportFiles && "reports/audit.md" in scoped.reportFiles)
        assertFalse("docs/Gone.md" in base.reportFiles)

        myFixture.addFileToProject("src/demo/Added.java", "class Added {}\n")
        val changed = load { files.snapshot() }
        assertNotSame(base, changed)
        assertTrue(changed.index.hasExactFile("src/demo/Added.java"))
    }

    fun `test opening a report file jumps to the requested line`() {
        val widgetFile = myFixture.addFileToProject("src/demo/Widget.java", sampleJava).virtualFile

        // Line 5 is line index 4.
        assertTrue(openReportFile(project, "src/demo/Widget.java", 5..6))
        val editor = FileEditorManager.getInstance(project).selectedTextEditor!!
        assertEquals(
            widgetFile,
            com.intellij.openapi.fileEditor.FileDocumentManager
                .getInstance()
                .getFile(editor.document),
        )
        assertEquals(4, editor.document.getLineNumber(editor.caretModel.offset))

        val asyncTask =
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
                openReportFileAsync(project, "src/demo/Widget.java", 3..3)
            }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Async file open should complete", { asyncTask.isCompleted }, 10)
            assertTrue(kotlinx.coroutines.runBlocking { asyncTask.await() })
        } finally {
            asyncTask.cancel()
        }
        val asyncEditor = FileEditorManager.getInstance(project).selectedTextEditor!!
        assertEquals(widgetFile, FileDocumentManager.getInstance().getFile(asyncEditor.document))
        assertEquals(2, asyncEditor.document.getLineNumber(asyncEditor.caretModel.offset))
    }

    fun `test report viewer opens on the tab canvas, indexes project reports, and renders links in both modes`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)
        myFixture.addFileToProject("reports/audit.md", reportMarkdown)

        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))

            tab.openReportViewer()
            assertEquals(CanvasTabKey.ReportViewer, tab.canvas.selectedKey)
            assertTrue(tab.state.isShown(CanvasTabKey.ReportViewer))

            val builder = tab.canvas.reportViewerBuilder
            PlatformTestUtil.waitWithEventsDispatching("Project report files should be indexed", {
                "reports/audit.md" in builder.view.reportFiles
            }, 10)

            builder.openProjectFile("reports/audit.md")
            awaitRendered(builder)
            val rendered = builder.view.rendered!!
            val fileLinks = rendered.links.filter { it.kind == ReportTargetKind.FILE }
            assertEquals(2, fileLinks.size)
            assertEquals("src/demo/Widget.java", fileLinks[0].primaryPath)
            assertEquals(4..7, fileLinks[0].lines)
            assertEquals("src/demo/Widget.java", fileLinks[1].primaryPath)
            assertEquals(5..6, fileLinks[1].lines)
            assertTrue(fileLinks[1].contextual)

            assertTrue(rendered.links.any { it.kind == ReportTargetKind.DIRECTORY && it.primaryPath == "src/demo" })
            val panes = pageDescendants(tab.canvas).filterIsInstance<JEditorPane>()
            assertEquals(1, panes.size)

            // Switching to raw text keeps links active.
            builder.setRawTextMode(true)
            PlatformTestUtil.waitWithEventsDispatching("Raw text render should complete", {
                builder.view.rendered
                    ?.html
                    ?.contains("class=\"raw-text\"") == true
            }, 10)
            assertEquals(
                3,
                builder.view.rendered!!
                    .links.size,
            )

            // Pasted text works independently of disk files.
            builder.loadPastedText("Look at `Widget.java:L3`")
            PlatformTestUtil.waitWithEventsDispatching("Pasted text should render", {
                builder.view.rendered
                    ?.links
                    ?.singleOrNull()
                    ?.lines == 3..3
            }, 10)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test context picker for file and directory links works across code review and diff review`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)

        // Code Review context pick
        val codeTab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            codeTab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            val filePick =
                captureReportLinkContextPick(
                    project = project,
                    kind = ReportTargetKind.FILE,
                    path = "src/demo/Widget.java",
                    lines = 5..6,
                    reviewFiles = codeTab.state.snapshotFiles,
                    summaryTree = codeTab.state.summaries.tree,
                    reviewDestinations = codeTab.reviewDestinations(),
                    summaryActions = codeTab.contextSummaryActions,
                    openOnWall = { files, title -> codeTab.openCodeWall(files.filterIsInstance<dev.insight.model.CodeFile>(), title) },
                    openOnCanvas = null,
                ).invoke()!!
            val kinds = filePick.candidates.map { it.kind }
            assertTrue(ContextScopeKind.SELECTION in kinds)
            assertTrue(ContextScopeKind.LINE in kinds)
            assertTrue(ContextScopeKind.SYMBOL in kinds)
            assertTrue(ContextScopeKind.FILE in kinds)

            val defaultCtx = filePick.candidates[filePick.defaultIndex]
            val codeActions =
                ContextActionRegistry
                    .getInstance()
                    .actions(ContextRequest(project, defaultCtx, filePick.candidates, ContextOrigin.OTHER, filePick.data, null))
                    .map { it.id }
            assertTrue("open.editor" in codeActions)
            assertTrue("explore.codeWall" in codeActions)
            assertTrue("review.report_viewer" in codeActions)

            val dirPick =
                captureReportLinkContextPick(
                    project = project,
                    kind = ReportTargetKind.DIRECTORY,
                    path = "src/demo",
                    lines = null,
                    reviewFiles = codeTab.state.snapshotFiles,
                    summaryTree = codeTab.state.summaries.tree,
                    reviewDestinations = codeTab.reviewDestinations(),
                    summaryActions = codeTab.contextSummaryActions,
                    openOnWall = { files, title -> codeTab.openCodeWall(files.filterIsInstance<dev.insight.model.CodeFile>(), title) },
                    openOnCanvas = null,
                ).invoke()!!
            assertEquals(ContextScopeKind.DIRECTORY, dirPick.candidates.single().kind)
        } finally {
            Disposer.dispose(codeTab)
        }

        // Diff Review destination & context pick
        val diffTab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val reviewFile =
                ReviewFile(
                    "src/demo/Widget.java",
                    "/project/src/demo/Widget.java",
                    null,
                    "modified",
                    "@@ -4,4 +4,4 @@\n-    return x;\n+    return result;\n",
                    "fp1",
                    before = sampleJava,
                    after = sampleJava,
                )
            diffTab.update(ReviewSnapshot(listOf(reviewFile), emptyList()))
            diffTab.reviewDestinations().getValue(ReviewDestination.REPORT_VIEWER)()
            assertEquals(CanvasTabKey.ReportViewer, diffTab.canvas.selectedKey)

            val diffPick =
                captureReportLinkContextPick(
                    project = project,
                    kind = ReportTargetKind.FILE,
                    path = "src/demo/Widget.java",
                    lines = 5..6,
                    reviewFiles = diffTab.state.snapshotFiles,
                    summaryTree = diffTab.state.summaries.tree,
                    reviewDestinations = diffTab.reviewDestinations(),
                    summaryActions = diffTab.contextSummaryActions,
                    openOnWall = { files, title -> diffTab.openDiffsWall(files.filterIsInstance<ReviewFile>(), title) },
                    openOnCanvas = null,
                ).invoke()!!
            val diffKinds = diffPick.candidates.map { it.kind }
            assertTrue(ContextScopeKind.SELECTION in diffKinds)
            assertTrue(ContextScopeKind.FILE_DIFF in diffKinds)
            assertTrue(ContextScopeKind.FILE in diffKinds)
            val diffActions =
                ContextActionRegistry
                    .getInstance()
                    .actions(ContextRequest(project, diffPick.candidates[0], diffPick.candidates, ContextOrigin.OTHER, diffPick.data, null))
                    .map { it.id }
            assertTrue("open.diff" in diffActions)
            assertTrue("explore.diffsWall" in diffActions)
        } finally {
            Disposer.dispose(diffTab)
        }
    }

    fun `test deleted review file builds diff context pick from before side`() {
        val diffTab = DiffReviewWorkspace(project, { emptyList() }, {})
        try {
            val deletedFile =
                ReviewFile(
                    "src/demo/Deleted.java",
                    "/project/src/demo/Deleted.java",
                    "src/demo/Deleted.java",
                    "deleted",
                    "@@ -1,9 +0,0 @@\n-public class Widget {}\n",
                    "fp-del",
                    before = sampleJava,
                    after = null,
                )
            diffTab.update(ReviewSnapshot(listOf(deletedFile), emptyList()))

            val pick =
                captureReportLinkContextPick(
                    project = project,
                    kind = ReportTargetKind.FILE,
                    path = "src/demo/Deleted.java",
                    lines = 4..6,
                    reviewFiles = diffTab.state.snapshotFiles,
                    summaryTree = diffTab.state.summaries.tree,
                    reviewDestinations = diffTab.reviewDestinations(),
                    summaryActions = diffTab.contextSummaryActions,
                    openOnWall = { files, title -> diffTab.openDiffsWall(files.filterIsInstance<ReviewFile>(), title) },
                    openOnCanvas = null,
                ).invoke()
            assertNotNull(pick)
            val nonNullPick = pick!!
            val selection = nonNullPick.candidates.firstOrNull { it.kind == ContextScopeKind.SELECTION }
            assertNotNull(selection)
            assertEquals(SourceSide.BEFORE, selection!!.side)
            assertEquals(4..6, selection.lines)

            val kinds = nonNullPick.candidates.map { it.kind }
            assertTrue(ContextScopeKind.FILE_DIFF in kinds)

            val actions =
                ContextActionRegistry
                    .getInstance()
                    .actions(
                        ContextRequest(
                            project,
                            nonNullPick.candidates[0],
                            nonNullPick.candidates,
                            ContextOrigin.OTHER,
                            nonNullPick.data,
                            null,
                        ),
                    ).map { it.id }
            assertTrue("open.diff" in actions)
            assertTrue("explore.diffsWall" in actions)
        } finally {
            Disposer.dispose(diffTab)
        }
    }

    fun `test paste failure shows status notice in empty state and preserves loaded report`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder
            PlatformTestUtil.waitWithEventsDispatching("Project report index should load", {
                builder.view.indexLoaded
            }, 10)

            CopyPasteManager.getInstance().setContents(StringSelection(""))
            builder.pasteFromClipboard()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            assertNull(builder.view.errorMessage)
            assertNull(builder.view.source)
            assertEquals("Clipboard does not contain text.", builder.view.noticeMessage)
            val emptyStatus =
                pageDescendants(tab.canvas)
                    .filterIsInstance<JLabel>()
                    .first { it.name == "report-viewer-status" }
            assertEquals("Clipboard does not contain text.", emptyStatus.text)

            builder.loadPastedText("See `src/demo/Widget.java:L3`")
            awaitRendered(builder)
            assertNull(builder.view.noticeMessage)

            CopyPasteManager.getInstance().setContents(StringSelection("   "))
            builder.pasteFromClipboard()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            assertNull(builder.view.errorMessage)
            assertNotNull(builder.view.rendered)
            assertEquals(1, pageDescendants(tab.canvas).filterIsInstance<JEditorPane>().size)
            assertEquals("Clipboard does not contain text.", builder.view.noticeMessage)
            val readerStatus =
                pageDescendants(tab.canvas)
                    .filterIsInstance<JLabel>()
                    .first { it.name == "report-viewer-status" }
            assertEquals("Clipboard does not contain text.", readerStatus.text)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test switching report directories and reloading after edit renders fresh content`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)
        myFixture.addFileToProject("docs/first.md", "See Widget.java:L3\n")
        val secondVf = myFixture.addFileToProject("reports/second.md", "See Widget.java:L6\n").virtualFile

        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder
            PlatformTestUtil.waitWithEventsDispatching("Report files should be indexed", {
                "docs/first.md" in builder.view.reportFiles && "reports/second.md" in builder.view.reportFiles
            }, 10)

            builder.openProjectFile("docs/first.md")
            PlatformTestUtil.waitWithEventsDispatching("First report should render", {
                !builder.view.loading &&
                    builder.view.rendered
                        ?.links
                        ?.singleOrNull()
                        ?.lines == 3..3
            }, 10)

            // Switching across directories triggers both index refresh and disk read concurrently.
            builder.openProjectFile("reports/second.md")
            PlatformTestUtil.waitWithEventsDispatching("Second report should render with its own content", {
                !builder.view.loading &&
                    builder.view.source?.label == "reports/second.md" &&
                    builder.view.rendered != null
            }, 10)
            assertEquals("See Widget.java:L6\n", builder.view.rawContent)
            assertEquals(
                6..6,
                builder.view.rendered!!
                    .links
                    .single()
                    .lines,
            )

            WriteCommandAction.runWriteCommandAction(project) {
                FileDocumentManager.getInstance().getDocument(secondVf)!!.setText("See Widget.java:L7\n")
            }
            FileDocumentManager.getInstance().saveAllDocuments()

            builder.reload()
            PlatformTestUtil.waitWithEventsDispatching("Reloaded report should reflect edited disk content", {
                !builder.view.loading &&
                    builder.view.rendered
                        ?.links
                        ?.singleOrNull()
                        ?.lines == 7..7
            }, 10)
            assertEquals("See Widget.java:L7\n", builder.view.rawContent)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test preferred focus, filter list navigation, and report scroll persistence`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)
        for (i in 1..40) {
            val padded = i.toString().padStart(2, '0')
            myFixture.addFileToProject("reports/report-$padded.md", "# Report $padded\n\n- `src/demo/Widget.java:L4`\n")
        }

        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val manager = FileEditorManager.getInstance(project)
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder
            PlatformTestUtil.waitWithEventsDispatching("Report files should be indexed", {
                builder.view.reportFiles.size >= 40
            }, 10)

            val reportFile =
                manager.openFiles
                    .filterIsInstance<ReviewCanvasFile>()
                    .single { it.name.endsWith("Report viewer") }
            val editor = manager.getEditors(reportFile).single()
            val filterField =
                pageDescendants(tab.canvas)
                    .filterIsInstance<JBTextField>()
                    .single { it.name == REPORT_VIEWER_FILTER_NAME }
            assertSame(filterField, editor.preferredFocusedComponent)

            val list =
                pageDescendants(tab.canvas)
                    .filterIsInstance<JBList<*>>()
                    .single { it.name == REPORT_VIEWER_FILE_LIST_NAME }
            val listScroll =
                pageDescendants(tab.canvas)
                    .filterIsInstance<JScrollPane>()
                    .single { it.name == REPORT_VIEWER_FILE_LIST_SCROLL_NAME }

            fun layoutRecursively(component: java.awt.Component) {
                if (component is Container) {
                    component.doLayout()
                    component.components.forEach(::layoutRecursively)
                }
            }
            val top = generateSequence<java.awt.Component>(listScroll) { it.parent }.last()
            top.setBounds(0, 0, 1000, 400)
            layoutRecursively(top)
            assertTrue(
                "Expected partial list page for visibleRect=${list.visibleRect}",
                list.lastVisibleIndex > list.firstVisibleIndex && list.lastVisibleIndex < 39,
            )
            assertEquals(0, list.selectedIndex)

            fun triggerFilterKey(stroke: String) {
                val key =
                    filterField
                        .getInputMap(javax.swing.JComponent.WHEN_FOCUSED)
                        .get(KeyStroke.getKeyStroke(stroke))
                assertNotNull("Expected filter binding for $stroke", key)
                filterField.actionMap.get(key)!!.actionPerformed(ActionEvent(filterField, ActionEvent.ACTION_PERFORMED, ""))
            }

            triggerFilterKey("DOWN")
            assertEquals(1, list.selectedIndex)
            triggerFilterKey("UP")
            assertEquals(0, list.selectedIndex)
            triggerFilterKey("PAGE_DOWN")
            val pagedIndex = list.selectedIndex
            assertTrue("PAGE_DOWN should advance beyond one item, was $pagedIndex", pagedIndex > 1)
            triggerFilterKey("PAGE_UP")
            assertTrue("PAGE_UP should move back from $pagedIndex, was ${list.selectedIndex}", list.selectedIndex < pagedIndex)
            triggerFilterKey("DOWN")
            val expectedPath = list.selectedValue as String

            filterField.postActionEvent()
            PlatformTestUtil.waitWithEventsDispatching("Enter from filter field should render selected report", {
                !builder.view.loading && builder.view.source?.label == expectedPath && builder.view.rendered != null
            }, 10)

            val pane = reportPane(tab)
            assertSame(pane, editor.preferredFocusedComponent)

            val scroll =
                pageDescendants(tab.canvas)
                    .filterIsInstance<JScrollPane>()
                    .single { it.name == REPORT_VIEWER_SCROLL_NAME }
            scroll.viewport.extentSize = Dimension(320, 200)
            scroll.viewport.viewSize = Dimension(960, 1400)

            val nav = builder.navigation!!
            nav.navigate(pane, KeyStroke.getKeyStroke("DOWN"))
            val afterDown = scroll.verticalScrollBar.value
            assertTrue(afterDown > 0)
            assertEquals(afterDown, builder.view.scroll)

            nav.navigate(tab.canvas.editorPage(CanvasTabKey.ReportViewer), KeyStroke.getKeyStroke("DOWN"))
            assertTrue(scroll.verticalScrollBar.value > afterDown)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test report viewer scales the markdown and raw text pane fonts`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder
            val expected = UIUtil.getLabelFont().size2D * REPORT_TEXT_FONT_SCALE

            builder.loadPastedText(reportMarkdown)
            awaitRendered(builder, raw = false)
            assertEquals(expected, reportPane(tab).font.size2D, 0.01f)

            builder.setRawTextMode(true)
            awaitRendered(builder, raw = true)
            assertEquals(expected, reportPane(tab).font.size2D, 0.01f)
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test selected report prose is previewed and can be removed from the current view`() {
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val pickerLifetime = Disposer.newDisposable()
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder
            val report = "# Findings\n\nKeep **this excerpt** here."
            builder.loadPastedText(report)

            fun awaitReport(raw: Boolean = false) = awaitRendered(builder, raw)

            fun pane() = reportPane(tab)

            fun displayedText() = pane().document.let { it.getText(0, it.length) }

            awaitReport()
            val view = pane()
            val excerpt = "this excerpt"
            val start = displayedText().indexOf(excerpt)
            assertTrue(start >= 0)
            view.select(start, start + excerpt.length)
            val selection = ReportTextSelection.capture(view)!!
            var opened: String? = null
            val delete = view.actionMap.get("report-delete-selection")!!
            val pick =
                reportSelectionContextPick(
                    selection,
                    ReportSelectionActions(
                        openChat = { opened = it },
                        delete = { delete.actionPerformed(ActionEvent(view, ActionEvent.ACTION_PERFORMED, "")) },
                    ),
                    emptyMap(),
                )
            val picker =
                buildContextPicker(
                    project,
                    pick.candidates,
                    pick.defaultIndex,
                    pick.origin,
                    pick.data,
                    view,
                    pickerLifetime,
                ) { _, _ -> }
            assertEquals(excerpt, picker.preview.document.text)

            val request = ContextRequest(project, pick.candidates.single(), pick.candidates, pick.origin, pick.data, view)
            val actions = ContextActionRegistry.getInstance().actions(request).associateBy { it.id }
            assertFalse(actions.containsKey("ask.chat"))
            actions.getValue("ask.reportSelection").perform(request)
            assertEquals(excerpt, opened)
            actions.getValue("edit.deleteReportSelection").perform(request)
            assertTrue("Keep  here." in displayedText())
            assertEquals(report, builder.view.rawContent)

            builder.setRawTextMode(true)
            awaitReport(raw = true)
            assertTrue("**this excerpt**" in displayedText())
            builder.setRawTextMode(false)
            awaitReport()
            assertTrue("Keep  here." in displayedText())

            builder.reload()
            awaitReport()
            assertTrue("Keep this excerpt here." in displayedText())
        } finally {
            Disposer.dispose(pickerLifetime)
            Disposer.dispose(tab)
        }
    }

    fun `test selected text is deleted from the report file in markdown and raw modes`() {
        val original = "# Findings\n\nKeep this excerpt and **this excerpt** here.\n"
        val file = myFixture.addFileToProject("reports/edit.md", original).virtualFile
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder

            fun awaitReport(raw: Boolean = false) = awaitRendered(builder, raw)

            fun delete(
                excerpt: String,
                after: String = "",
            ) {
                val pane = reportPane(tab)
                val contextStart = pane.document.getText(0, pane.document.length).lastIndexOf(after + excerpt)
                assertTrue(contextStart >= 0)
                val start = contextStart + after.length
                pane.select(start, start + excerpt.length)
                val application = ApplicationManager.getApplication() as ApplicationImpl
                application.rwLock.releaseTheAcquiredWriteIntentLockThenExecuteActionAndTakeWriteIntentLockBack {
                    assertFalse(application.isReadAccessAllowed)
                    pane.actionMap.get("report-delete-selection").actionPerformed(ActionEvent(pane, ActionEvent.ACTION_PERFORMED, ""))
                }
            }

            fun diskText() = file.contentsToByteArray().toString(Charsets.UTF_8)

            builder.openProjectFile("reports/edit.md")
            awaitReport()
            delete("this excerpt")
            awaitReport()
            assertEquals("# Findings\n\nKeep this excerpt and  here.\n", diskText())

            builder.setRawTextMode(true)
            awaitReport(raw = true)
            delete(" and ")
            awaitReport(raw = true)
            assertEquals("# Findings\n\nKeep this excerpt here.\n", diskText())

            val document = FileDocumentManager.getInstance().getDocument(file)!!
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "New text\n") }
            delete("this excerpt")
            assertTrue(document.text.contains("this excerpt"))
            assertNotNull(builder.view.noticeMessage)

            builder.reload()
            awaitReport(raw = true)
            assertEquals("New text\n# Findings\n\nKeep this excerpt here.\n", builder.view.rawContent)
            delete("\n", after = "Findings")
            awaitReport(raw = true)
            assertEquals("New text\n# Findings\nKeep this excerpt here.\n", diskText())
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test text is deleted from a report longer than the read limit`() {
        // Blank filler keeps rendering cheap while the file is longer than what the viewer reads.
        val tail = " ".repeat(4_100_000) + "\nTail\n"
        val file = myFixture.addFileToProject("reports/long.md", "Keep this excerpt here.\n$tail").virtualFile
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            tab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder

            fun delete(excerpt: String) {
                awaitRendered(builder)
                val pane = reportPane(tab)
                val start = pane.document.getText(0, pane.document.length).indexOf(excerpt)
                assertTrue(start >= 0)
                pane.select(start, start + excerpt.length)
                pane.actionMap.get("report-delete-selection").actionPerformed(ActionEvent(pane, ActionEvent.ACTION_PERFORMED, ""))
                assertNull(builder.view.noticeMessage)
            }

            builder.openProjectFile("reports/long.md")
            delete("this ")
            delete("excerpt ")
            assertTrue(file.contentsToByteArray().toString(Charsets.UTF_8) == "Keep here.\n$tail")
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test selected report text offers its linked files as one scope opening them all`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)
        myFixture.addFileToProject("src/demo/Gadget.java", "package demo;\n\npublic class Gadget {}\n")
        val tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        val pickerLifetime = Disposer.newDisposable()
        try {
            tab.update(
                codeSnapshot(
                    codeFile("src/demo/Widget.java", sampleJava),
                    codeFile("src/demo/Gadget.java", "package demo;\n\npublic class Gadget {}\n"),
                ),
            )
            tab.openReportViewer()
            val builder = tab.canvas.reportViewerBuilder
            builder.loadPastedText(
                "Fix `src/demo/Widget.java:L4-L5`, then `src/demo/Gadget.java` and `src/demo/Widget.java:L7` in `src/demo/`.\n",
            )
            PlatformTestUtil.waitWithEventsDispatching("Report should render", {
                !builder.view.loading &&
                    builder.view.rendered
                        ?.links
                        ?.isNotEmpty() == true
            }, 10)
            val pane = reportPane(tab)
            pane.selectAll()
            val selection = ReportTextSelection.capture(pane)!!
            val links = reportLinksIn(pane.document, selection.start, selection.end, builder.view.rendered!!.links)
            var walled: List<String>? = null
            val pick =
                reportSelectionContextPick(
                    selection,
                    ReportSelectionActions({}, {}),
                    emptyMap(),
                    links,
                    reviewFiles = tab.state.snapshotFiles,
                    openOnWall = { files, _ -> walled = files.map { it.path } },
                )

            val (text, linked) = pick.candidates
            assertEquals(ContextScopeKind.SELECTION, text.kind)
            assertEquals("Links in selection", linked.label)
            assertEquals(listOf("src/demo/Widget.java", "src/demo/Gadget.java"), linked.files)
            assertTrue(linked.text, "src/demo/Widget.java:L4-L5" in linked.text && "src/demo/Gadget.java" in linked.text)
            assertTrue(linked.text, "src/demo/ (directory)" in linked.text)
            val picker = buildContextPicker(project, pick.candidates, 1, pick.origin, pick.data, pane, pickerLifetime) { _, _ -> }
            assertEquals(linked.text, picker.preview.document.text)

            fun actions(context: dev.insight.context.CodeContext) =
                ContextActionRegistry
                    .getInstance()
                    .actions(ContextRequest(project, context, pick.candidates, pick.origin, pick.data, pane))
                    .associateBy { it.id }
            val textActions = actions(text)
            assertTrue(
                textActions.keys.toString(),
                "ask.reportSelection" in textActions &&
                    "explore.codeWall" !in textActions &&
                    "open.linkedEditors" !in textActions,
            )
            val linkActions = actions(linked)
            assertTrue(
                linkActions.keys.toString(),
                linkActions.keys.containsAll(
                    listOf(
                        "open.linkedEditors",
                        "explore.linkedCanvas",
                        "explore.codeWall",
                        "ask.chat",
                    ),
                ),
            )
            assertFalse(linkActions.keys.toString(), "ask.reportSelection" in linkActions || "edit.deleteReportSelection" in linkActions)

            val request = ContextRequest(project, linked, pick.candidates, pick.origin, pick.data, pane)
            linkActions.getValue("explore.codeWall").perform(request)
            assertEquals(listOf("src/demo/Widget.java", "src/demo/Gadget.java"), walled)

            linkActions.getValue("open.linkedEditors").perform(request)
            val manager = FileEditorManager.getInstance(project)
            assertTrue(manager.openFiles.map { it.name }.containsAll(listOf("Widget.java", "Gadget.java")))
            val editor = manager.selectedTextEditor!!
            assertEquals("Widget.java", FileDocumentManager.getInstance().getFile(editor.document)?.name)
            assertEquals(3, editor.caretModel.logicalPosition.line)
        } finally {
            Disposer.dispose(pickerLifetime)
            Disposer.dispose(tab)
        }
    }

    fun `test single line report link selects line scope by default and diff file wires canvas line without summary tree`() {
        myFixture.addFileToProject("src/demo/Widget.java", sampleJava)

        val codeTab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        try {
            codeTab.update(codeSnapshot(codeFile("src/demo/Widget.java", sampleJava)))
            val linePick =
                captureReportLinkContextPick(
                    project = project,
                    kind = ReportTargetKind.FILE,
                    path = "src/demo/Widget.java",
                    lines = 6..6,
                    reviewFiles = codeTab.state.snapshotFiles,
                    summaryTree = codeTab.state.summaries.tree,
                    reviewDestinations = codeTab.reviewDestinations(),
                    summaryActions = codeTab.contextSummaryActions,
                    openOnWall = null,
                    openOnCanvas = null,
                ).invoke()!!
            assertEquals(0, linePick.defaultIndex)
            assertEquals(ContextScopeKind.LINE, linePick.candidates[linePick.defaultIndex].kind)
            assertEquals(6..6, linePick.candidates[linePick.defaultIndex].lines)
        } finally {
            Disposer.dispose(codeTab)
        }

        val reviewFile =
            ReviewFile(
                "src/demo/Widget.java",
                "/project/src/demo/Widget.java",
                null,
                "modified",
                "@@ -4,4 +4,4 @@\n-    return x;\n+    return result;\n",
                "fp1",
                before = sampleJava,
                after = sampleJava,
            )
        var openedNode: SummaryNode? = null
        val diffPick =
            captureReportLinkContextPick(
                project = project,
                kind = ReportTargetKind.FILE,
                path = "src/demo/Widget.java",
                lines = 6..6,
                reviewFiles = listOf(reviewFile),
                summaryTree = null,
                reviewDestinations = emptyMap(),
                summaryActions = null,
                openOnWall = null,
                openOnCanvas = { node -> openedNode = node },
            ).invoke()!!
        assertEquals(0, diffPick.defaultIndex)
        assertEquals(ContextScopeKind.LINE, diffPick.candidates[diffPick.defaultIndex].kind)
        val callback = diffPick.data[ContextKeys.OPEN_ON_CANVAS]
        assertNotNull(callback)
        callback!!(diffPick.candidates[diffPick.defaultIndex])
        assertEquals("src/demo/Widget.java", openedNode?.path)
        assertEquals(6..6, openedNode?.lines)
    }

    private fun reportPane(tab: ReviewWorkspace<*, *>): JEditorPane =
        pageDescendants(tab.canvas).filterIsInstance<JEditorPane>().single { it.name == REPORT_VIEWER_PANE_NAME }

    /** Waits for a rendered report; [raw] also waits for that mode. */
    private fun awaitRendered(
        builder: ReportViewerCanvasCard,
        raw: Boolean? = null,
    ) {
        PlatformTestUtil.waitWithEventsDispatching("Report should render", {
            val rendered = builder.view.rendered
            !builder.view.loading && rendered != null && (raw == null || rendered.isPlainText == raw)
        }, 20)
    }
}
