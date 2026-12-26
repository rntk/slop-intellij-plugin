package dev.insight.canvas

import com.google.gson.JsonObject
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiDocumentManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import java.awt.Container
import java.awt.Dimension
import java.awt.Point
import java.nio.file.Files
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JViewport

class CanvasDynamicLoadingTest : LightJavaCodeInsightFixtureTestCase() {
    private val panelSize = Dimension(1200, 800)

    private fun buttons(container: Container): List<JButton> =
        container.components.flatMap {
            (if (it is JButton) listOf(it) else emptyList()) + (if (it is Container) buttons(it) else emptyList())
        }

    private fun labels(container: Container): List<JLabel> =
        container.components.flatMap {
            (if (it is JLabel) listOf(it) else emptyList()) + (if (it is Container) labels(it) else emptyList())
        }

    fun testChunkedDirectoryLoadingConnectsAcrossBatchesAndPersistsCursor() {
        val f1 = myFixture.addFileToProject("scope/F1.java", "class F1 { void call() { F5.help(); } }")
        myFixture.addFileToProject("scope/F2.java", "class F2 {}")
        myFixture.addFileToProject("scope/F3.java", "class F3 {}")
        myFixture.addFileToProject("scope/F4.java", "class F4 {}")
        myFixture.addFileToProject("scope/F5.java", "class F5 { static void help() {} }")
        myFixture.addFileToProject("scope/F6.java", "class F6 {}")
        myFixture.addFileToProject("scope/F7.java", "class F7 {}")
        myFixture.addFileToProject("scope/F8.java", "class F8 {}")

        val directory = f1.virtualFile.parent
        val opened = runInCanvasBackground { openCanvasSessionFile(project, directory, store = null) }!!
        val storePath = Files.createTempDirectory("dir-chunked")
        try {
            val store = CanvasSessionStore(storePath)
            val services = testServices(store)
            val saved =
                withCanvasPanel(project, opened, services = services, loadChunk = 3, size = panelSize) { panel ->
                    assertEquals(4, panel.cardViews.size)
                    assertEquals(4, panel.model.cards.size)
                    assertNotNull(panel.model.session.directoryCursor)
                    assertEquals(1, panel.moreCards.size)
                    val loadMoreBtn = buttons(panel).single { it.name == "canvas-load-more" }
                    assertTrue(loadMoreBtn.isVisible)
                    assertEquals("Load more (3 / 8)", loadMoreBtn.text)

                    val job = panel.loadMore()!!
                    PlatformTestUtil.waitWithEventsDispatching("Directory chunk 2 should load", { job.isCompleted }, 30)
                    assertEquals(7, panel.cardViews.size)
                    assertEquals(7, panel.model.cards.size)
                    val f1Card = panel.model.cards.single { it.title == "F1.java" }
                    val f5Card = panel.model.cards.single { it.title == "F5.java" }
                    assertEquals("Batch 2 file connects to Batch 1 caller", f1Card.id, f5Card.parentId)
                    assertNotNull(panel.model.session.directoryCursor)
                    assertTrue(store.save(panel.model.session))
                    panel.model.session
                }

            val restored = store.load(saved.id)!!
            assertEquals(saved.directoryCursor, restored.directoryCursor)
            withCanvasPanel(project, opened, restored, services, loadChunk = 10, size = panelSize) { reopened ->
                assertEquals(7, reopened.cardViews.size)
                assertEquals(2, reopened.controller.pendingDirectoryCount)
                assertEquals(1, reopened.moreCards.size)

                val finalJob = reopened.loadMore()!!
                PlatformTestUtil.waitWithEventsDispatching("Remaining directory files should load", { finalJob.isCompleted }, 30)
                assertEquals(9, reopened.cardViews.size)
                assertNull(reopened.model.session.directoryCursor)
                assertTrue(reopened.moreCards.isEmpty())
                assertFalse(buttons(reopened).single { it.name == "canvas-load-more" }.isVisible)
            }
        } finally {
            storePath.toFile().deleteRecursively()
        }
    }

    fun testChunkedSavedSessionLoadsOnDemandForJumpAndToolsAndRefreshesLoadedOnly() {
        val code =
            """
            class Flow {
                void entry() { a(); b(); c(); d(); }
                void a() { a1(); }
                void a1() { a2(); }
                void a2() { int v = 1; }
                void b() { b1(); }
                void b1() { int v = 2; }
                void c() { c1(); }
                void c1() { c2(); }
                void c2() { int v = 3; }
                void d() { int v = 4; }
            }
            """.trimIndent()
        val file = myFixture.configureByText("Flow.java", code)
        val initialOpened = canvasSessionFile(project, file)
        val builderModel = CanvasSessionModel(CanvasSession.new("Flow.java"))
        val builder = CanvasSessionController(project, file.virtualFile, initialOpened.exploration, initialOpened.root, builderModel)
        Disposer.register(testRootDisposable, builder)
        runInCanvasBackground { builder.loadRoot() }

        val a = builder.open(CANVAS_ROOT, "a")
        val b = builder.open(CANVAS_ROOT, "b")
        val c = builder.open(CANVAS_ROOT, "c")
        val d = builder.open(CANVAS_ROOT, "d")
        val a1 = builder.open(a.id, "a1")
        val a2 = builder.open(a1.id, "a2")
        val b1 = builder.open(b.id, "b1")
        val c1 = builder.open(c.id, "c1")
        val c2 = builder.open(c1.id, "c2")
        val savedSession = builderModel.session
        assertEquals(10, savedSession.cards.size)

        val opened = canvasSessionFile(project, file, savedSession)
        withCanvasPanel(project, opened, savedSession, loadChunk = 3, size = panelSize) { panel ->
            assertEquals("Only root + 3 initial cards are mounted", 4, panel.cardViews.size)
            assertEquals("All 10 cards remain in session model", 10, panel.model.cards.size)
            assertTrue(setOf(CANVAS_ROOT, a.id, b.id, c.id).all { it in panel.cardViews })
            assertFalse(d.id in panel.cardViews)
            assertEquals(setOf("more:$CANVAS_ROOT", "more:${a.id}", "more:${b.id}", "more:${c.id}"), panel.moreCards.keys)

            // Branch-specific loadMore loads only b's deferred subtree.
            val branchJob = panel.loadMore(b.id)!!
            PlatformTestUtil.waitWithEventsDispatching("Branch b should load", { branchJob.isCompleted }, 30)
            assertTrue(b1.id in panel.cardViews)
            assertFalse(a1.id in panel.cardViews)
            assertFalse("more:${b.id}" in panel.moreCards)

            // Edit file and refresh: refreshes loaded subset only while leaving deferred c1/c2 unloaded.
            WriteCommandAction.runWriteCommandAction(project) {
                val doc = PsiDocumentManager.getInstance(project).getDocument(file)!!
                doc.setText(code.replace("int v = 1;", "int v = 99;"))
                PsiDocumentManager.getInstance(project).commitDocument(doc)
            }
            val refreshJob = panel.refresh()!!
            PlatformTestUtil.waitWithEventsDispatching("Refresh should finish", { refreshJob.isCompleted && panel.ready }, 30)
            assertFalse(c1.id in panel.cardViews)
            assertFalse(c2.id in panel.cardViews)

            // On-demand chain load for deep deferred card a2.
            val loadedA2 = runInCanvasBackground { panel.ensureCardLoaded(a2.id) }
            assertTrue(loadedA2)
            assertTrue(a1.id in panel.cardViews)
            assertTrue(a2.id in panel.cardViews)
            assertTrue(
                panel.controller
                    .source(a2.id)!!
                    .text
                    .contains("int v = 99;"),
            )
            assertFalse("more:${a.id}" in panel.moreCards)

            // LLM tools dynamically load deferred card c2 when queried/shown.
            val tools = canvasTools(panel.actions, CANVAS_ROOT)
            val showArgs = JsonObject().apply { addProperty("card", c2.id) }
            val shownMsg = runInCanvasBackground { tools.first { it.definition.name == "show_card" }.call(showArgs) }
            assertTrue(shownMsg.contains(c2.id))
            assertTrue(c1.id in panel.cardViews)
            assertTrue(c2.id in panel.cardViews)
        }
    }

    fun testPendingFilesPersistPerSessionAndDoNotLeakAcrossSessionSwitches() {
        val root = myFixture.addFileToProject("PRoot.java", "class PRoot {}")
        val f1 = myFixture.addFileToProject("P1.java", "class P1 {}")
        val f2 = myFixture.addFileToProject("P2.java", "class P2 {}")
        val f3 = myFixture.addFileToProject("P3.java", "class P3 {}")

        val prepared =
            runInCanvasBackground {
                prepareLinkedFilesCanvas(
                    project,
                    listOf(root, f1, f2, f3).map { CanvasLinkedFile(it.virtualFile) },
                    "Linked",
                    initialLimit = 1,
                )
            }!!
        assertEquals(2, prepared.file.session.cards.size)
        assertEquals(2, prepared.file.session.pendingFiles.size)

        val storePath = Files.createTempDirectory("pending-sessions")
        try {
            val store = CanvasSessionStore(storePath)
            val services = testServices(store)
            withCanvasPanel(project, prepared.file, services = services, loadChunk = 1, size = panelSize) { panel1 ->
                val job1 = panel1.loadMore()!!
                PlatformTestUtil.waitWithEventsDispatching("First pending batch should load", { job1.isCompleted }, 30)
                assertEquals(3, panel1.cardViews.size)
                assertEquals(1, panel1.controller.pendingLinkedFiles.size)
            }

            // Switching to an unrelated session on the same CanvasSessionFile must not inherit pendingFiles.
            val unrelated = CanvasSession.new(prepared.file.rootPath, "Unrelated")
            withCanvasPanel(project, prepared.file, unrelated, services, loadChunk = 1, size = panelSize) { panelOther ->
                assertTrue(panelOther.controller.pendingLinkedFiles.isEmpty())
                assertTrue(panelOther.moreCards.isEmpty())
                assertEquals(1, panelOther.cardViews.size)
            }

            // Reopening the first session from store preserves only the remaining unconsumed pending file.
            val reloaded = store.load(prepared.file.session.id)!!
            assertEquals(3, reloaded.cards.size)
            assertEquals(1, reloaded.pendingFiles.size)
            withCanvasPanel(project, prepared.file, reloaded, services, loadChunk = 10, size = panelSize) { panelReopened ->
                assertEquals(3, panelReopened.cardViews.size)
                assertEquals(1, panelReopened.moreCards.size)
                val job2 = panelReopened.loadMore()!!
                PlatformTestUtil.waitWithEventsDispatching("Remaining pending file should load", { job2.isCompleted }, 30)
                assertEquals(4, panelReopened.cardViews.size)
                assertTrue(panelReopened.controller.pendingLinkedFiles.isEmpty())
                assertTrue(panelReopened.moreCards.isEmpty())
                assertTrue(
                    panelReopened.model.session.pendingFiles
                        .isEmpty(),
                )
            }
        } finally {
            storePath.toFile().deleteRecursively()
        }
    }

    fun testPendingLinkedFilesRetainRetryableErrorsAndConsumeUnavailable() {
        val root = myFixture.addFileToProject("RRoot.java", "class RRoot { int x = 1; }")
        val f1 = myFixture.addFileToProject("R1.java", "class R1 {}")
        val f2 = myFixture.addFileToProject("R2.java", "class R2 {}")
        val notes = myFixture.addFileToProject("notes.txt", "plain text")
        val missing = myFixture.addFileToProject("missing.txt", "will be deleted")
        val f3 = myFixture.addFileToProject("R3.java", "class R3 {}")

        val prepared =
            runInCanvasBackground {
                prepareLinkedFilesCanvas(
                    project,
                    listOf(root, f1, f2, notes, missing, f3).map { CanvasLinkedFile(it.virtualFile) },
                    "Retryable",
                    initialLimit = 1,
                )
            }!!
        assertEquals(4, prepared.file.session.pendingFiles.size)

        WriteCommandAction.runWriteCommandAction(project) {
            missing.virtualFile.delete(this)
        }

        withCanvasPanel(project, prepared.file, loadChunk = 3, size = panelSize) { panel ->
            WriteCommandAction.runWriteCommandAction(project) {
                val doc = PsiDocumentManager.getInstance(project).getDocument(root)!!
                doc.setText("class RRoot { int x = 2; }")
                PsiDocumentManager.getInstance(project).commitDocument(doc)
            }

            val staleJob = panel.loadMore()!!
            PlatformTestUtil.waitWithEventsDispatching("Stale loadMore should finish", { staleJob.isCompleted }, 30)
            assertEquals("Retryable error keeps all pending files", 4, panel.controller.pendingLinkedFiles.size)
            assertEquals(2, panel.cardViews.size)
            assertTrue("Continuation card stays visible", panel.moreCards.isNotEmpty())
            val staleStatus = labels(panel).single { it.name == "canvas-status" }.text
            assertTrue(staleStatus, staleStatus.contains("Refresh the canvas"))

            val refreshJob = panel.refresh()!!
            PlatformTestUtil.waitWithEventsDispatching("Refresh should finish", { refreshJob.isCompleted && panel.ready }, 30)

            val batchJob = panel.loadMore()!!
            PlatformTestUtil.waitWithEventsDispatching("Retried loadMore should finish", { batchJob.isCompleted }, 30)
            assertEquals("R2 and notes.txt open; missing.txt is skipped as unavailable", 4, panel.cardViews.size)
            val notesCard = panel.model.cards.single { it.filePath == "notes.txt" }
            assertEquals(CardKind.ATTACHMENT, notesCard.kind)
            assertEquals("plain text", panel.controller.source(notesCard.id)?.text)
            assertEquals(1, panel.controller.pendingLinkedFiles.size)
            val unavailableStatus = labels(panel).single { it.name == "canvas-status" }.text
            assertTrue(unavailableStatus, unavailableStatus.contains("Not shown:") && unavailableStatus.contains("missing.txt"))

            val finalJob = panel.loadMore()!!
            PlatformTestUtil.waitWithEventsDispatching("Final pending file should load", { finalJob.isCompleted }, 30)
            assertEquals(5, panel.cardViews.size)
            assertTrue(panel.controller.pendingLinkedFiles.isEmpty())
            assertTrue(panel.moreCards.isEmpty())
        }
    }

    fun testDirectoryBatchStillOpensWholeFileWhenExcerptCardIsOpen() {
        val f1 = myFixture.addFileToProject("scope2/F1.java", "class F1 { void call() { F5.help(); } }")
        myFixture.addFileToProject("scope2/F2.java", "class F2 {}")
        myFixture.addFileToProject("scope2/F5.java", "class F5 { static void help() {} }")

        val directory = f1.virtualFile.parent
        val opened = runInCanvasBackground { openCanvasSessionFile(project, directory, store = null) }!!
        withCanvasPanel(project, opened, loadChunk = 2, size = panelSize) { panel ->
            val f1Card = panel.model.cards.single { it.title == "F1.java" }
            assertFalse(panel.openByName(f1Card.id, "help").wholeFile)

            val moreJob = panel.loadMore()!!
            PlatformTestUtil.waitWithEventsDispatching("Directory batch 2 should load", { moreJob.isCompleted }, 30)
            assertTrue(
                "Whole-file card for F5.java must still be created",
                panel.model.cards.any { it.wholeFile && it.filePath.endsWith("F5.java") },
            )
            assertEquals(1, panel.model.cards.count { it.wholeFile && it.filePath.endsWith("F5.java") })
        }
    }

    fun testDirectoryBatchReconcilesClosedParentBeforeAppending() {
        val f1 = myFixture.addFileToProject("scope3/A.java", "class A { void call() { C.help(); } }")
        myFixture.addFileToProject("scope3/B.java", "class B {}")
        myFixture.addFileToProject("scope3/C.java", "class C { static void help() {} }")

        val directory = f1.virtualFile.parent
        val opened = runInCanvasBackground { openCanvasSessionFile(project, directory, store = null) }!!
        val model = CanvasSessionModel(opened.session)
        val controller = CanvasSessionController(project, opened.source, opened.exploration, opened.root, model)
        Disposer.register(testRootDisposable, controller)

        runInCanvasBackground {
            controller.loadRoot()
            controller.initializeDirectory(limit = 2) { _, _ -> }
        }
        val aCard = model.cards.single { it.title == "A.java" }
        var removed = false
        val added =
            runInCanvasBackground {
                controller.loadMoreDirectoryFiles(limit = 1) { _, _ ->
                    if (!removed) {
                        removed = true
                        model.remove(aCard.id)
                    }
                }
            }
        val cCard = added.single()
        assertEquals(CANVAS_ROOT, cCard.parentId)
        assertEquals(CANVAS_ROOT, model.card(cCard.id)!!.parentId)
    }

    fun testDirectoryBatchRevalidatesPendingFilesAgainstSandbox() {
        val first = myFixture.addFileToProject("scope4/A.java", "class A {}")
        val pending = myFixture.addFileToProject("scope4/B.txt", "SECRET=1")

        val directory = first.virtualFile.parent
        val opened = runInCanvasBackground { openCanvasSessionFile(project, directory, store = null) }!!
        val model = CanvasSessionModel(opened.session)
        val controller = CanvasSessionController(project, opened.source, opened.exploration, opened.root, model)
        Disposer.register(testRootDisposable, controller)

        runInCanvasBackground {
            controller.loadRoot()
            controller.initializeDirectory(limit = 1) { _, _ -> }
        }
        assertEquals(1, controller.pendingDirectoryCount)
        WriteCommandAction.runWriteCommandAction(project) { pending.virtualFile.rename(this, ".env") }

        val added = runInCanvasBackground { controller.loadMoreDirectoryFiles(limit = 1) { _, _ -> } }
        assertTrue(added.isEmpty())
        assertEquals(0, controller.pendingDirectoryCount)
        assertFalse(model.cards.any { it.text.contains("SECRET") || it.filePath.endsWith(".env") })
    }

    fun testDeferredCardViewMountsWithUpdatedSnapshotMetadataAfterRestore() {
        val code =
            """
            class Moved {
                void entry() { a(); b(); }
                void a() {}
                void b() {
                    int v = 1;
                }
            }
            """.trimIndent()
        val file = myFixture.configureByText("Moved.java", code)
        val initialOpened = canvasSessionFile(project, file)
        val builderModel = CanvasSessionModel(CanvasSession.new("Moved.java"))
        val builder = CanvasSessionController(project, file.virtualFile, initialOpened.exploration, initialOpened.root, builderModel)
        Disposer.register(testRootDisposable, builder)
        runInCanvasBackground { builder.loadRoot() }

        builder.open(CANVAS_ROOT, "a")
        val b = builder.open(CANVAS_ROOT, "b")
        val savedSession = builderModel.session

        WriteCommandAction.runWriteCommandAction(project) {
            val doc = PsiDocumentManager.getInstance(project).getDocument(file)!!
            doc.setText(code.replace("void b()", "\n\n\n\n\n    void b()"))
            PsiDocumentManager.getInstance(project).commitDocument(doc)
        }

        val opened = canvasSessionFile(project, file, savedSession)
        withCanvasPanel(project, opened, savedSession, loadChunk = 1, size = panelSize) { panel ->
            assertFalse(b.id in panel.cardViews)

            assertTrue(runInCanvasBackground { panel.ensureCardLoaded(b.id) })
            val updated = panel.model.card(b.id)!!
            assertEquals(b.firstLine + 5, updated.firstLine)
            assertEquals(
                updated.firstLine,
                panel.cardViews
                    .getValue(b.id)
                    .card.firstLine,
            )
        }
    }

    fun testHibernatingAndMaterializingFoldedDiffCardPreservesFoldState() {
        val code =
            """
            class DiffFold {
                void entry() { helper(); }
                void helper() {
                    int x = 1;
                }
            }
            """.trimIndent()
        val file = myFixture.configureByText("DiffFold.java", code)
        val plain = canvasSessionFile(project, file)
        val patch = "@@ -4,1 +4,1 @@\n-        int x = 0;\n+        int x = 1;\n"
        val opened =
            CanvasSessionFile(
                plain.source,
                plain.rootPath,
                plain.exploration,
                plain.root,
                plain.session,
                mapOf(file.virtualFile.path to patch),
            )
        val services = testServices()
        val panel = CanvasSessionPanel(project, opened, plain.session, services) {}
        try {
            panel.setSize(1200, 800)
            PlatformTestUtil.waitWithEventsDispatching("Canvas should open", { panel.ready }, 30)
            val helperId = panel.openByName(CANVAS_ROOT, "helper").id
            val view = panel.cardViews.getValue(helperId)
            val section = view.components.filterIsInstance<CanvasSourceSection>().single()

            clickLabel(section.diffTab)
            assertTrue(section.showsDiff)
            clickLabel(section.diffTab)
            assertTrue(CardSection.SOURCE in view.card.folded)
            assertFalse(section.body.isVisible)

            var modelChanges = 0
            val sub = panel.model.subscribe { modelChanges++ }
            try {
                view.hibernateSource()
                assertTrue(view.hibernated)
                view.materializeSource()
                assertFalse(view.hibernated)
                assertEquals("Materializing must not modify the model", 0, modelChanges)
                assertTrue(CardSection.SOURCE in panel.model.card(helperId)!!.folded)
                assertTrue(section.showsDiff)
                assertFalse(section.body.isVisible)
                assertNotNull(view.diffPane)
            } finally {
                sub.dispose()
            }
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testViewportEditorHibernationFreesOffscreenEditorsAndRematerializesOnFocus() {
        val code =
            buildString {
                append("class Many {\n")
                for (i in 1..7) {
                    append("    void m$i() {\n")
                    for (line in 1..15) append("        int x_${i}_$line = $line;\n")
                    append("    }\n")
                }
                append("}\n")
            }
        val file = myFixture.configureByText("Many.java", code)
        val services = testServices()
        val session = CanvasSession.new("Many.java")
        val panel =
            CanvasSessionPanel(
                project,
                canvasSessionFile(project, file, session),
                session,
                services,
                loadChunk = 20,
                activeEditorLimit = 4,
                activeEditorTarget = 3,
            ) {}
        try {
            panel.setSize(1200, 450)
            PlatformTestUtil.waitWithEventsDispatching("Root should load", { panel.ready }, 30)
            for (i in 1..7) panel.openByName(CANVAS_ROOT, "m$i")
            repeat(2) { relayout(panel) }
            val viewport = panel.canvas.parent as JViewport
            viewport.viewPosition = Point(0, 0)
            panel.editors.reconcile()

            val materializedCount = panel.cardViews.values.count { !it.hibernated && it.sourcePane != null }
            assertTrue("Active editors ($materializedCount) must not exceed limit 4", materializedCount <= 4)
            assertFalse("Root never hibernates", panel.cardViews.getValue(CANVAS_ROOT).hibernated)
            val hibernatedView = panel.cardViews.values.firstOrNull { it.hibernated }
            assertNotNull("Far off-screen cards should hibernate", hibernatedView)
            assertNull(hibernatedView!!.sourcePane)

            panel.showPausedSource(hibernatedView.id)
            panel.editors.reconcile()
            assertFalse("Manually loaded source should survive reconciliation", hibernatedView.hibernated)
            val anotherPaused = panel.cardViews.values.first { it.hibernated }
            panel.showPausedSource(anotherPaused.id)
            panel.editors.reconcile()
            assertFalse("Most recently loaded source should survive reconciliation", anotherPaused.hibernated)

            runInCanvasBackground { panel.actions.show(hibernatedView.id) }
            assertFalse("Showing a hibernated card must re-materialize its editor", hibernatedView.hibernated)
            assertNotNull(hibernatedView.sourcePane)
            assertEquals(panel.controller.source(hibernatedView.id)!!.text, hibernatedView.sourcePane!!.source.text)

            // A hidden tab keeps the editor that holds the selection.
            panel.editors.setTabSelected(false)
            val selectedPane = hibernatedView.sourcePane!!
            selectedPane.editor.selectionModel.setSelection(0, 10)
            panel.editors.hibernateHidden()
            assertSame(selectedPane, hibernatedView.sourcePane)
            assertNotNull(selectedPane.selection())
            selectedPane.clearSelection()

            // Without a selection, it hibernates all non-root cards; re-selecting restores visible cards.
            panel.editors.hibernateHidden()
            assertFalse("Root never hibernates", panel.cardViews.getValue(CANVAS_ROOT).hibernated)
            assertTrue(
                "All non-root cards should hibernate when hidden",
                panel.cardViews
                    .filterKeys { it != CANVAS_ROOT }
                    .values
                    .all { it.hibernated },
            )
            panel.editors.setTabSelected(true)
            assertTrue(
                "Visible cards should re-materialize when the tab is re-selected",
                panel.cardViews
                    .filterKeys { it != CANVAS_ROOT }
                    .values
                    .any { !it.hibernated && it.sourcePane != null },
            )
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testScrollingUnderActiveEditorLimitRematerializesHibernatedCard() {
        val code =
            buildString {
                append("class SmallCanvas {\n")
                for (i in 1..6) {
                    append("    void m$i() {\n")
                    for (line in 1..25) append("        int x_${i}_$line = $line;\n")
                    append("    }\n")
                }
                append("}\n")
            }
        val file = myFixture.configureByText("SmallCanvas.java", code)
        val services = testServices()
        val session = CanvasSession.new("SmallCanvas.java")
        val panel =
            CanvasSessionPanel(
                project,
                canvasSessionFile(project, file, session),
                session,
                services,
                loadChunk = 20,
                activeEditorLimit = 16,
                activeEditorTarget = 12,
            ) {}
        try {
            panel.setSize(600, 350)
            PlatformTestUtil.waitWithEventsDispatching("Root should load", { panel.ready }, 30)
            for (i in 1..6) panel.openByName(CANVAS_ROOT, "m$i")
            repeat(2) { relayout(panel) }
            assertTrue("Card count (${panel.cardViews.size}) should be <= 16", panel.cardViews.size <= 16)

            val viewport = panel.canvas.parent as JViewport
            viewport.viewPosition = Point(0, 0)
            // Simulate tab switch hibernation + return so distant cards start hibernated while nearby cards restore.
            panel.editors.setTabSelected(false)
            panel.editors.hibernateHidden()
            panel.editors.setTabSelected(true)

            val hibernatedView = panel.cardViews.values.firstOrNull { it.hibernated && it.id != CANVAS_ROOT }
            assertNotNull("Expected a distant card to hibernate even under activeEditorLimit", hibernatedView)
            assertNull(hibernatedView!!.sourcePane)

            // Scroll directly to the hibernated card without calling reconcileActiveEditors() manually.
            viewport.viewPosition = Point(hibernatedView.x, hibernatedView.y)
            PlatformTestUtil.waitWithEventsDispatching(
                "Scrolled-to hibernated card should re-materialize via viewportSync",
                { !hibernatedView.hibernated && hibernatedView.sourcePane != null },
                10,
            )
            assertFalse(hibernatedView.hibernated)
            assertNotNull(hibernatedView.sourcePane)
            assertEquals(panel.controller.source(hibernatedView.id)!!.text, hibernatedView.sourcePane!!.source.text)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testLinkedFilesCanvasWithLinesScrollsRootChildAndDeferredCards() {
        val root = myFixture.addFileToProject("LLRoot.java", longClass("LLRoot"))
        val f1 = myFixture.addFileToProject("LL1.java", longClass("LL1"))
        val f2 = myFixture.addFileToProject("LL2.java", longClass("LL2"))

        val prepared =
            runInCanvasBackground {
                prepareLinkedFilesCanvas(
                    project,
                    listOf(
                        CanvasLinkedFile(root.virtualFile, line = 70),
                        CanvasLinkedFile(f1.virtualFile, line = 55),
                        CanvasLinkedFile(f2.virtualFile, line = 80),
                    ),
                    "Linked with lines",
                    initialLimit = 1,
                )
            }!!
        assertEquals(
            69,
            prepared.file.session.root.symbol
                ?.line,
        )
        assertEquals(
            54,
            prepared.file.session.cards
                .last()
                .symbol
                ?.line,
        )
        assertEquals(
            79,
            prepared.file.session.pendingFiles
                .single()
                .line,
        )

        val storePath = Files.createTempDirectory("linked-lines-session")
        try {
            val store = CanvasSessionStore(storePath)
            assertTrue(store.save(prepared.file.session))
            val reloaded = store.load(prepared.file.session.id)!!
            assertEquals(69, reloaded.root.symbol?.line)
            assertEquals(
                54,
                reloaded.cards
                    .last()
                    .symbol
                    ?.line,
            )
            assertEquals(79, reloaded.pendingFiles.single().line)

            val services = testServices(store)
            withCanvasPanel(project, prepared.file, reloaded, services, loadChunk = 1, size = Dimension(1200, 600)) { panel ->
                repeat(2) { relayout(panel) }
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

                val rootPane = panel.cardViews.getValue(CANVAS_ROOT).sourcePane!!
                assertEquals(69, rootPane.editor.document.getLineNumber(rootPane.pickedRange!!.first))
                assertTrue("Root card should scroll to line 70", rootPane.editor.scrollingModel.visibleArea.y > 0)

                val childView = panel.cardViews.values.single { it.card.filePath.endsWith("LL1.java") }
                childView.materializeSource()
                repeat(2) { relayout(panel) }
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                val childPane = childView.sourcePane!!
                assertEquals(54, childPane.editor.document.getLineNumber(childPane.pickedRange!!.first))
                assertTrue("Child card should scroll to line 55", childPane.editor.scrollingModel.visibleArea.y > 0)

                val job = panel.loadMore()!!
                PlatformTestUtil.waitWithEventsDispatching("Pending card should load", { job.isCompleted }, 30)
                val deferredView = panel.cardViews.values.single { it.card.filePath.endsWith("LL2.java") }
                deferredView.materializeSource()
                repeat(2) { relayout(panel) }
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                val deferredPane = deferredView.sourcePane!!
                assertEquals(79, deferredPane.editor.document.getLineNumber(deferredPane.pickedRange!!.first))
                assertTrue("Deferred card should scroll to line 80", deferredPane.editor.scrollingModel.visibleArea.y > 0)
            }
        } finally {
            storePath.toFile().deleteRecursively()
        }
    }

    fun testHiddenTabRearmsHibernationAfterLoadRefreshAndRematerialize() {
        val code =
            buildString {
                append("class HiddenCanvas {\n")
                for (i in 1..10) append("    int v$i = $i;\n")
                append("}\n")
            }
        val root = myFixture.addFileToProject("HiddenRoot.java", code)
        val child = myFixture.addFileToProject("HiddenChild.java", code)
        val prepared =
            runInCanvasBackground {
                prepareLinkedFilesCanvas(
                    project,
                    listOf(CanvasLinkedFile(root.virtualFile), CanvasLinkedFile(child.virtualFile)),
                    "Hidden hibernation",
                    initialLimit = 2,
                )
            }!!
        val services = testServices()
        val panel = CanvasSessionPanel(project, prepared.file, prepared.file.session, services) {}
        try {
            panel.setSize(1000, 600)
            // Deselect while still loading and simulate the 5s timer firing early while !ready.
            panel.editors.setTabSelected(false)
            panel.editors.hibernateHidden()
            assertFalse("Simulated timer fire should leave hiddenHibernate stopped", panel.editors.hiddenHibernateScheduled)
            PlatformTestUtil.waitWithEventsDispatching("Canvas should finish loading", { panel.ready }, 30)
            assertTrue("Hidden tab must re-arm hibernation once ready", panel.editors.hiddenHibernateScheduled)
            panel.editors.hibernateHidden()
            val childView = panel.cardViews.values.single { it.id != CANVAS_ROOT }
            assertTrue("Non-root card should hibernate after load completes while hidden", childView.hibernated)

            // Re-materializing a card while hidden must re-arm hibernation again.
            panel.showPausedSource(childView.id)
            assertFalse(childView.hibernated)
            assertTrue("Hidden tab must re-arm hibernation after card materializes", panel.editors.hiddenHibernateScheduled)
            panel.editors.hibernateHidden()
            assertTrue("Re-materialized card should hibernate again while hidden", childView.hibernated)

            // Refreshing while hidden after an early timer fire must re-arm hibernation on completion.
            panel.editors.setTabSelected(true)
            childView.materializeSource()
            panel.editors.setTabSelected(false)
            val refreshJob = panel.refresh()!!
            panel.editors.hibernateHidden()
            assertFalse(panel.editors.hiddenHibernateScheduled)
            PlatformTestUtil.waitWithEventsDispatching("Refresh should complete", { refreshJob.isCompleted && panel.ready }, 30)
            assertTrue("Hidden tab must re-arm hibernation after refresh completes", panel.editors.hiddenHibernateScheduled)
            panel.editors.hibernateHidden()
            assertTrue("Non-root card should hibernate after refresh completes while hidden", childView.hibernated)
        } finally {
            Disposer.dispose(panel)
        }
    }
}
