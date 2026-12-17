package dev.insight.context.actions

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextArea
import dev.insight.agent.SourceSide
import dev.insight.codereview.CodeFile
import dev.insight.codereview.CodeMatchEditor
import dev.insight.codereview.CodeMatchFile
import dev.insight.codereview.CodeMatchSource
import dev.insight.codereview.DeepTopicsFile
import dev.insight.codereview.DeepTopicsTarget
import dev.insight.context.CodeContext
import dev.insight.context.ContextAction
import dev.insight.context.ContextActionRegistry
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextRequest
import dev.insight.context.ContextScopeKind
import dev.insight.context.ContextSummaryActions
import dev.insight.context.ReviewDestination
import dev.insight.context.ScopedReviewDestination
import dev.insight.context.captureEditorPick
import dev.insight.context.directoryScope
import dev.insight.context.location
import dev.insight.context.reviewDiffPick
import dev.insight.context.toMarkdown
import dev.insight.diff.ReviewFile
import dev.insight.review.SummaryKind
import java.awt.datatransfer.DataFlavor

/** The built-in context actions registered through the extension point, run through [ContextAction.perform]. */
class ContextActionsPlatformTest : BasePlatformTestCase() {
    private val source =
        """
        class Outer {
            int value;

            void render(int x) {
                int y = <caret>x + 1;
                value = y;
            }
        }
        """.trimIndent()

    private fun pick(): ContextPick {
        val file = myFixture.configureByText("Outer.java", source)
        return captureEditorPick(project, ContextOrigin.EDITOR, myFixture.editor, file.virtualFile)()
    }

    private fun request(
        pick: ContextPick,
        kind: ContextScopeKind,
        symbolName: String? = null,
    ): ContextRequest {
        val context = pick.candidates.first { it.kind == kind && (symbolName == null || it.symbol?.name == symbolName) }
        return ContextRequest(project, context, pick.candidates, pick.origin, pick.data, null)
    }

    private fun action(id: String) = ContextAction.EP_NAME.extensionList.first { it.id == id }

    fun testEveryBuiltInActionIsRegisteredWithAUniqueId() {
        val ids = ContextAction.EP_NAME.extensionList.map { it.id }
        assertEquals(ids.toSet().size, ids.size)
        assertTrue(
            ids.toString(),
            ids.containsAll(
                listOf(
                    "open.editor",
                    "open.diff",
                    "explore.canvas",
                    "explore.canvasRelated",
                    "explore.callGraph",
                    "explore.sideBySide",
                    "explore.summaryTree",
                    "explore.topics",
                    "explore.deepTopics",
                    "explore.codeHeatmap",
                    "explore.codeMatch",
                    "explore.atoms",
                    "explore.errorHandling",
                    "explore.summarizeFile",
                    "explore.summarizeFileDiff",
                    "explore.summarizeDirectory",
                    "ask.chat",
                    "ask.reportSelection",
                    "edit.deleteReportSelection",
                    "open.linkedEditors",
                    "explore.linkedCanvas",
                    "copy.markdown",
                    "copy.markdownWithSummaries",
                    "copy.references",
                    "copy.saveMarkdown",
                    "git.stage",
                    "git.commit",
                ),
            ),
        )
        for (action in ContextAction.EP_NAME.extensionList) {
            assertTrue(action.id, action.title.isNotBlank() && !action.title.startsWith("!"))
            assertTrue(action.id, action.group in listOf("Open", "Explore", "Ask", "Edit", "Copy", "Review views"))
        }
    }

    fun testRegisteredOverrideReplacesTheExtensionEverywhereUntilDisposed() {
        val registry = ContextActionRegistry.getInstance()
        val request = request(pick(), ContextScopeKind.LINE)
        val extension = action("copy.markdown")
        assertSame(extension, registry.actions(request).single { it.id == "copy.markdown" })
        val unavailable =
            object : ContextAction {
                override val id = "copy.markdown"
                override val title = "Override"
                override val group = "Copy"

                override fun isAvailable(request: ContextRequest) = false

                override fun perform(request: ContextRequest) {}
            }
        val scope = Disposer.newDisposable()
        try {
            registry.register(unavailable, scope)
            assertSame(unavailable, registry.all().single { it.id == "copy.markdown" })
            // The unavailable override hides the extension rather than falling back to it.
            assertTrue(registry.actions(request).none { it.id == "copy.markdown" })
        } finally {
            Disposer.dispose(scope)
        }
        assertSame(extension, registry.all().single { it.id == "copy.markdown" })
        assertSame(extension, registry.actions(request).single { it.id == "copy.markdown" })
    }

    fun testRegistryOffersTheActionsOfAFunctionSymbol() {
        val request = request(pick(), ContextScopeKind.SYMBOL, "render")
        val ids = ContextActionRegistry.getInstance().actions(request).map { it.id }
        assertEquals(
            setOf(
                "open.editor",
                "explore.canvas",
                "explore.codeWall",
                "explore.callGraph",
                "explore.sideBySide",
                "explore.deepTopics",
                "explore.codeHeatmap",
                "explore.codeMatch",
                "explore.summarizeFile",
                "ask.chat",
                "copy.markdown",
                "copy.references",
                "copy.saveMarkdown",
            ),
            ids.toSet(),
        )
    }

    fun testSummaryGenerationUsesTheOwningReviewAndSelectedScope() {
        val requested = mutableListOf<Pair<String, SummaryKind>>()
        val data =
            ContextData().put(
                ContextKeys.SUMMARY_GENERATION,
                ContextSummaryActions(
                    { path, kind -> (path to kind) !in requested },
                    { path, kind -> requested.add(path to kind) },
                ),
            )

        fun summarize(
            context: CodeContext,
            expected: String,
        ) {
            val request = ContextRequest(project, context, listOf(context), ContextOrigin.OTHER, data, null)
            val actions = ContextActionRegistry.getInstance().actions(request).filter { it.id.startsWith("explore.summarize") }
            assertEquals(listOf(expected), actions.map { it.id })
            actions.single().perform(request)
            assertFalse(actions.single().isAvailable(request))
        }
        val source = request(pick(), ContextScopeKind.SYMBOL, "render").context
        summarize(source, "explore.summarizeFile")
        val directory = directoryScope("src", listOf(CodeFile("src/Only.java", "/repo/src/Only.java", "text")))
        summarize(directory, "explore.summarizeDirectory")
        val renamed = ReviewFile("src/New.java", "/repo/src/New.java", "src/Old.java", "renamed", "patch", "id")
        data.put(ContextKeys.REVIEW_FILE, renamed)
        val before = source.copy(path = renamed.previousPath, side = SourceSide.BEFORE)
        summarize(before, "explore.summarizeFileDiff")
        val change = before.copy(kind = ContextScopeKind.CHANGE, path = null, files = listOf(renamed.path, source.path!!))
        val request = ContextRequest(project, change, listOf(change), ContextOrigin.OTHER, data, null)
        assertTrue(ContextActionRegistry.getInstance().actions(request).none { it.id.startsWith("explore.summarize") })
        assertEquals(listOf(source.path to SummaryKind.FILE, "src" to SummaryKind.DIRECTORY, renamed.path to SummaryKind.FILE), requested)
    }

    fun testDiffsWallRequiresHostAndReceivesTheSelectedContext() {
        val original = request(pick(), ContextScopeKind.LINE)
        val wall = action("explore.diffsWall")
        assertFalse(wall.isAvailable(original))
        var chosen: dev.insight.context.CodeContext? = null
        val data = ContextData().put(ContextKeys.OPEN_ON_DIFFS_WALL) { context -> chosen = context }
        val request = ContextRequest(project, original.context, original.candidates, ContextOrigin.OTHER, data, null)
        assertTrue(wall.isAvailable(request))
        wall.perform(request)
        assertEquals(original.context, chosen)
        assertFalse(wall.isAvailable(ContextRequest(project, original.context, original.candidates, ContextOrigin.DIFFS_WALL, data, null)))
    }

    fun testReviewViewsUseOnlyHostDestinations() {
        val original = request(pick(), ContextScopeKind.LINE)
        val registered = ContextAction.EP_NAME.extensionList.filter { it.group == "Review views" }
        assertEquals(
            ReviewDestination.entries.map { "review.${it.name.lowercase()}" }.toSet() + "review.atoms.scope",
            registered.map { it.id }.toSet(),
        )
        val actions = listOf(SessionSummaryTreeAction(), SessionTopicsAction(), SessionWordsAction())
        actions.forEach { assertFalse(it.isAvailable(original)) }
        val opened = mutableListOf<ReviewDestination>()
        val destinations = listOf(ReviewDestination.TREE, ReviewDestination.TOPICS, ReviewDestination.WORDS)
        val data =
            ContextData().put(
                ContextKeys.REVIEW_DESTINATIONS,
                destinations.associateWith { destination ->
                    {
                        opened.add(destination)
                        Unit
                    }
                },
            )
        val request = ContextRequest(project, original.context, original.candidates, original.origin, data, null)
        actions.forEach {
            assertTrue(it.isAvailable(request))
            it.perform(request)
        }
        assertEquals(destinations, opened)
        assertFalse(SessionMovesAction().isAvailable(request))
    }

    fun testAtomsOpenTheWholeReviewOrOnlyThePickedFiles() {
        val directory = directoryScope("src", listOf(CodeFile("src/A.java", "/repo/src/A.java", "text")))
        val elsewhere = directoryScope("lib", listOf(CodeFile("lib/B.java", "/repo/lib/B.java", "text")))
        val opened = mutableListOf<CodeContext?>()
        val destination = ScopedReviewDestination({ context -> "src/A.java" in context.files }) { opened.add(it) }
        val data = ContextData().put(ContextKeys.REVIEW_DESTINATIONS, mapOf(ReviewDestination.ATOMS to destination))

        fun request(context: CodeContext) = ContextRequest(project, context, listOf(context), ContextOrigin.OTHER, data, null)
        val scoped = action("review.atoms.scope")
        assertTrue(scoped.isAvailable(request(directory)))
        assertFalse(scoped.isAvailable(request(elsewhere)))
        assertFalse(scoped.isAvailable(request(request(pick(), ContextScopeKind.LINE).context)))
        scoped.perform(request(directory))
        action("review.atoms").perform(request(elsewhere))
        assertEquals(listOf(directory, null), opened)
        // A plain destination opens only the whole review.
        val plain = ContextData().put(ContextKeys.REVIEW_DESTINATIONS, mapOf(ReviewDestination.ATOMS to {}))
        assertFalse(scoped.isAvailable(ContextRequest(project, directory, listOf(directory), ContextOrigin.OTHER, plain, null)))
    }

    fun testCopyPutsTheMarkdownOnTheClipboard() {
        val request = request(pick(), ContextScopeKind.SYMBOL, "render")
        action("copy.markdown").perform(request)
        val copied = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)
        assertEquals(request.context.toMarkdown(), copied)
        assertTrue(copied!!.contains("void render(int x)"))
    }

    private fun clipboard() = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor)

    private fun copyAndWait(
        id: String,
        request: ContextRequest,
    ): String? {
        CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(""))
        action(id).perform(request)
        com.intellij.openapi.application.impl.NonBlockingReadActionImpl
            .waitForAsyncTaskCompletion()
        com.intellij.testFramework.PlatformTestUtil
            .dispatchAllEventsInIdeEventQueue()
        return clipboard()
    }

    fun testCopyReferencesNamesThePathAndLines() {
        val request = request(pick(), ContextScopeKind.SYMBOL, "render")
        action("copy.references").perform(request)
        assertEquals(request.context.location(), clipboard())
    }

    fun testCopyOfADirectoryReadsItsFiles() {
        val a = myFixture.addFileToProject("lib/A.java", "class A {}")
        myFixture.addFileToProject("lib/sub/B.java", "class B {}")
        val directory =
            CodeContext(
                ContextScopeKind.DIRECTORY,
                "Directory lib",
                "lib",
                null,
                null,
                SourceSide.CURRENT,
                "A.java\nsub/",
                files = emptyList(),
            )
        val data = ContextData().put(ContextKeys.VIRTUAL_FILE, a.virtualFile.parent)
        val request = ContextRequest(project, directory, listOf(directory), ContextOrigin.OTHER, data, null)
        val copied = copyAndWait("copy.markdown", request)!!
        assertTrue(copied, copied.startsWith("# Directory lib `lib/`"))
        assertTrue(copied, copied.contains("**File A.java** `lib/A.java`\n```java\nclass A {}\n```"))
        assertTrue(copied, copied.contains("class B {}"))
        assertEquals("lib/A.java\nlib/sub/B.java", copyAndWait("copy.references", request))
    }

    fun testCopyOfACutFileExportsTheCapturedSourceRatherThanTheChangedFile() {
        val captured = (1..5000).joinToString("\n", postfix = "\n") { "captured line $it" }
        val file = myFixture.addFileToProject("big/Captured.txt", "changed since the review\n")
        val pick =
            dev.insight.context.capturedSourcePick(
                project,
                ContextOrigin.OTHER,
                "big/Captured.txt",
                file.virtualFile.path,
                captured,
                null,
            )
        val copied = copyAndWait("copy.markdown", request(pick, ContextScopeKind.FILE))!!
        assertTrue(copied.contains("captured line 5000\n"))
        assertFalse(copied.contains("changed since the review"))
    }

    fun testCopyOfACutHunkRecoversTheWholeHunkFromThePatch() {
        val added = (1..5000).joinToString("") { "+added line $it\n" }
        val patch = "@@ -1 +1,5001 @@\n a\n$added"
        val after = "a\n" + (1..5000).joinToString("") { "added line $it\n" }
        val review = ReviewFile("src/Big.java", "/nowhere/src/Big.java", null, "modified", patch, "1", "a\n", after)
        val pick = reviewDiffPick(project, ContextOrigin.OTHER, review, 3, SourceSide.AFTER, null)
        val hunk = request(pick, ContextScopeKind.HUNK)
        assertTrue(dev.insight.context.isCappedText(hunk.context.text))
        val copied = copyAndWait("copy.markdown", hunk)!!
        assertTrue(copied.contains("+added line 5000\n"))
    }

    fun testCopyOfALongReportSelectionKeepsTheWholeSelection() {
        val text = (1..5000).joinToString("\n") { "report line $it" }
        val pick =
            dev.insight.review.ui.reportSelectionContextPick(
                dev.insight.review.ui
                    .ReportTextSelection(0, text.length, text),
                dev.insight.context.ReportSelectionActions({}),
                emptyMap(),
            )
        val copied = copyAndWait("copy.markdown", request(pick, ContextScopeKind.SELECTION))!!
        assertTrue(copied.contains("report line 5000"))
        assertFalse(copied.contains("truncated"))
    }

    fun testCopyReferencesOfADirectoryListsFilesPastTheContentLimit() {
        val big = myFixture.addFileToProject("refs/A.txt", "x".repeat(1_100_000))
        myFixture.addFileToProject("refs/B.txt", "b")
        myFixture.addFileToProject("refs/C.txt", "c")
        val directory =
            CodeContext(
                ContextScopeKind.DIRECTORY,
                "Directory refs",
                "refs",
                null,
                null,
                SourceSide.CURRENT,
                "",
                files = emptyList(),
            )
        val data = ContextData().put(ContextKeys.VIRTUAL_FILE, big.virtualFile.parent)
        val request = ContextRequest(project, directory, listOf(directory), ContextOrigin.OTHER, data, null)
        assertEquals("refs/A.txt\nrefs/B.txt\nrefs/C.txt", copyAndWait("copy.references", request))
    }

    fun testCopyOfAChangeExportsEachFileDiffFromTheReview() {
        val first = ReviewFile("src/A.java", "/nowhere/src/A.java", null, "modified", "@@ -1 +1 @@\n-a\n+b\n", "1", "a\n", "b\n")
        val second = ReviewFile("src/B.java", "/nowhere/src/B.java", null, "added", "@@ -0,0 +1 @@\n+c\n", "2", null, "c\n")
        val change = dev.insight.context.changeScope(listOf(first, second), SourceSide.AFTER)
        val summary =
            CodeContext(ContextScopeKind.SUMMARY, "Change summary", null, null, null, SourceSide.AFTER, "Adds c.", files = change.files)
        val data = ContextData().put(dev.insight.diff.REVIEW_CONTEXT_FILES, listOf(first, second))
        val request = ContextRequest(project, change, listOf(change, summary), ContextOrigin.OTHER, data, null)
        val copied = copyAndWait("copy.markdownWithSummaries", request)!!
        assertTrue(copied, copied.indexOf("Adds c.") < copied.indexOf("**Diff of A.java** `src/A.java`"))
        assertTrue(copied, copied.contains("**Diff of B.java** `src/B.java`\n```diff\n@@ -0,0 +1 @@\n+c\n```"))
    }

    fun testOpenInEditorSelectsTheRange() {
        val pick = pick()
        val request = request(pick, ContextScopeKind.SYMBOL, "render")
        // Move away so that opening has something to do.
        myFixture.editor.caretModel.moveToOffset(0)
        myFixture.editor.selectionModel.removeSelection()
        action("open.editor").perform(request)
        val editor = FileEditorManager.getInstance(project).selectedTextEditor!!
        val document = editor.document
        assertEquals(document.getLineStartOffset(3), editor.selectionModel.selectionStart)
        assertEquals(document.getLineEndOffset(6), editor.selectionModel.selectionEnd)
        assertEquals(3, document.getLineNumber(editor.caretModel.offset))
    }

    fun testOpenInEditorFindsAProjectFileWithoutAHostFile() {
        val pick = pick()
        val request = request(pick, ContextScopeKind.LINE)
        val data = ContextData()
        assertNull(data[ContextKeys.VIRTUAL_FILE])
        val bare = ContextRequest(project, request.context, request.candidates, ContextOrigin.CODE_WALL, data, null)
        // The path is project-relative to the in-memory root, so only the absolute path resolves it.
        assertTrue(action("open.editor").isAvailable(bare))
        action("open.editor").perform(bare)
        val editor = FileEditorManager.getInstance(project).selectedTextEditor!!
        assertEquals(4, editor.document.getLineNumber(editor.selectionModel.selectionStart))
    }

    fun testDiffReviewSeparatesSingleFileCanvasFromRelatedDiffCanvas() {
        val before = "class A {\n    void run() {\n        int x = 1;\n    }\n}\n"
        val after = "class A {\n    void run() {\n        int x = 2;\n    }\n}\n"
        val patch = "@@ -2,3 +2,3 @@\n     void run() {\n-        int x = 1;\n+        int x = 2;\n     }\n"
        val reviewFile = ReviewFile("src/A.java", "/nowhere/src/A.java", null, "modified", patch, "1", before, after)
        val relatedOpened = mutableListOf<CodeContext>()
        val data = ContextData().put(ContextKeys.OPEN_ON_CANVAS) { context -> relatedOpened += context }
        val diffPick = reviewDiffPick(project, ContextOrigin.DIFFS_WALL, reviewFile, 3, SourceSide.AFTER, listOf(reviewFile), data)

        for (kind in listOf(ContextScopeKind.SYMBOL, ContextScopeKind.HUNK, ContextScopeKind.FILE_DIFF, ContextScopeKind.FILE)) {
            val req = request(diffPick, kind)
            val ids =
                ContextActionRegistry
                    .getInstance()
                    .actions(req)
                    .map { it.id }
                    .toSet()
            assertTrue(kind.name, "explore.canvas" in ids)
            assertTrue(kind.name, "explore.canvasRelated" in ids)
        }

        val symbolRequest = request(diffPick, ContextScopeKind.SYMBOL, "run")
        action("explore.canvas").perform(symbolRequest)
        assertEquals(emptyList<CodeContext>(), relatedOpened)

        action("explore.canvasRelated").perform(symbolRequest)
        assertEquals(listOf(symbolRequest.context), relatedOpened)

        val editorPick = pick()
        val editorIds =
            ContextActionRegistry
                .getInstance()
                .actions(request(editorPick, ContextScopeKind.SYMBOL, "render"))
                .map { it.id }
                .toSet()
        assertTrue("explore.canvas" in editorIds)
        assertFalse("explore.canvasRelated" in editorIds)
    }

    fun testScopedViewsAreOfferedForFileDirectoryAndNonPatchChangeScopes() {
        val fileReq = request(pick(), ContextScopeKind.FILE)
        val fileIds =
            ContextActionRegistry
                .getInstance()
                .actions(fileReq)
                .map { it.id }
                .toSet()
        assertTrue("explore.topics" in fileIds)
        assertTrue("explore.deepTopics" in fileIds)
        assertTrue("explore.atoms" in fileIds)
        assertTrue("explore.errorHandling" in fileIds)

        val dir = directoryScope("src", listOf(CodeFile("src/A.java", "/repo/src/A.java", "text")))
        val dirIds =
            ContextActionRegistry
                .getInstance()
                .actions(ContextRequest(project, dir, listOf(dir), ContextOrigin.OTHER, ContextData(), null))
                .map { it.id }
                .toSet()
        assertTrue("explore.topics" in dirIds)
        assertTrue("explore.deepTopics" in dirIds)
        assertTrue("explore.atoms" in dirIds)
        assertTrue("explore.errorHandling" in dirIds)

        val nonPatchChange =
            CodeContext(
                ContextScopeKind.CHANGE,
                "Canvas walk: A",
                null,
                null,
                null,
                SourceSide.CURRENT,
                "src/A.java\nsrc/B.java",
                isPatch = false,
                files = listOf("src/A.java", "src/B.java"),
            )
        val changeIds =
            ContextActionRegistry
                .getInstance()
                .actions(ContextRequest(project, nonPatchChange, listOf(nonPatchChange), ContextOrigin.OTHER, ContextData(), null))
                .map { it.id }
                .toSet()
        assertTrue("explore.topics" in changeIds)
        assertTrue("explore.deepTopics" in changeIds)
        assertTrue("explore.atoms" in changeIds)
        assertTrue("explore.errorHandling" in changeIds)
        assertFalse("explore.codeHeatmap" in changeIds)

        val patchChange = nonPatchChange.copy(isPatch = true)
        val patchIds =
            ContextActionRegistry
                .getInstance()
                .actions(ContextRequest(project, patchChange, listOf(patchChange), ContextOrigin.OTHER, ContextData(), null))
                .map { it.id }
                .toSet()
        assertFalse("explore.topics" in patchIds)
        assertFalse("explore.deepTopics" in patchIds)
        assertFalse("explore.atoms" in patchIds)
        assertFalse("explore.errorHandling" in patchIds)

        val lineIds =
            ContextActionRegistry
                .getInstance()
                .actions(request(pick(), ContextScopeKind.LINE))
                .map { it.id }
                .toSet()
        assertFalse("explore.topics" in lineIds)
        assertFalse("explore.deepTopics" in lineIds)
        assertFalse("explore.atoms" in lineIds)
        assertFalse("explore.errorHandling" in lineIds)

        val coveredData =
            ContextData().put(
                ContextKeys.REVIEW_DESTINATIONS,
                mapOf(ReviewDestination.ATOMS to ScopedReviewDestination({ ctx -> "src/A.java" in ctx.files }) {}),
            )
        val coveredIds =
            ContextActionRegistry
                .getInstance()
                .actions(ContextRequest(project, dir, listOf(dir), ContextOrigin.OTHER, coveredData, null))
                .map { it.id }
                .toSet()
        assertTrue("review.atoms.scope" in coveredIds)
        assertFalse("explore.atoms" in coveredIds)
        assertTrue("explore.topics" in coveredIds)
        assertTrue("explore.errorHandling" in coveredIds)
    }

    fun testDeepTopicsOpensDiffFileItselfFromFileDiffScope() {
        val before = "class Diffed {\n    void run() {\n        int x = 1;\n    }\n}\n"
        val after = "class Diffed {\n    void run() {\n        int x = 2;\n    }\n}\n"
        val patch = "@@ -2,3 +2,3 @@\n     void run() {\n-        int x = 1;\n+        int x = 2;\n     }\n"
        val virtual = myFixture.addFileToProject("src/Diffed.java", after).virtualFile
        val reviewFile = ReviewFile("src/Diffed.java", virtual.path, null, "modified", patch, "1", before, after)

        val afterPick = reviewDiffPick(project, ContextOrigin.DIFFS_WALL, reviewFile, 2, SourceSide.AFTER, listOf(reviewFile))
        val afterReq = request(afterPick, ContextScopeKind.FILE_DIFF)
        val deepTopics = action("explore.deepTopics")
        assertTrue(deepTopics.isAvailable(afterReq))

        val manager = FileEditorManager.getInstance(project)
        try {
            deepTopics.perform(afterReq)
            val opened = manager.openFiles.filterIsInstance<DeepTopicsFile>().single()
            assertEquals(DeepTopicsTarget.File("src/Diffed.java", virtual.path, "Diffed.java"), opened.target)
        } finally {
            manager.openFiles.filterIsInstance<DeepTopicsFile>().forEach(manager::closeFile)
        }

        val beforePick = reviewDiffPick(project, ContextOrigin.DIFFS_WALL, reviewFile, 2, SourceSide.BEFORE, listOf(reviewFile))
        val beforeReq = request(beforePick, ContextScopeKind.FILE_DIFF)
        assertFalse(deepTopics.isAvailable(beforeReq))
    }

    fun testCodeMatchOpensTheReviewScopeAtTheContextWhenTheReviewCoversIt() {
        val line = request(pick(), ContextScopeKind.LINE)
        val explore = action("explore.codeMatch")
        val review = action("review.code_match")
        assertTrue(explore.isAvailable(line))
        assertFalse(review.isAvailable(line))
        val opened = mutableListOf<CodeContext?>()
        val covered = setOf(line.context.path!!)
        val destination = ScopedReviewDestination({ context -> context.files.any { it in covered } }) { opened += it }
        val data = ContextData().put(ContextKeys.REVIEW_DESTINATIONS, mapOf(ReviewDestination.CODE_MATCH to destination))
        val request = ContextRequest(project, line.context, line.candidates, line.origin, data, null)
        assertFalse(explore.isAvailable(request))
        assertTrue(review.isAvailable(request))
        review.perform(request)
        assertEquals(listOf<CodeContext?>(line.context), opened)
        val elsewhere = line.context.copy(path = "other/File.java", files = listOf("other/File.java"))
        val outside = ContextRequest(project, elsewhere, listOf(elsewhere), line.origin, data, null)
        review.perform(outside)
        assertEquals(listOf(line.context, null), opened)
    }

    fun testCodeMatchSearchesTheProjectWithThePickedCodeAsTheReference() {
        val symbol = request(pick(), ContextScopeKind.SYMBOL, "render")
        val manager = FileEditorManager.getInstance(project)
        try {
            action("explore.codeMatch").perform(symbol)
            val opened = manager.openFiles.filterIsInstance<CodeMatchFile>().single()
            val target = (opened.source as CodeMatchSource.Target).target as DeepTopicsTarget.Directory
            assertEquals("", target.path)
            // The light test editor manager opens a text editor, so build the Code match editor the provider would.
            val editor = CodeMatchEditor(project, opened).also { Disposer.register(testRootDisposable, it) }
            val areas = descendants(editor.component).filterIsInstance<JBTextArea>()
            val area = areas.singleOrNull { it.name == "code-match-reference-code" }
            assertNotNull("${editor.javaClass.name}: ${areas.map { it.name }}", area)
            assertEquals(symbol.context.text, area!!.text)
        } finally {
            manager.openFiles.filterIsInstance<CodeMatchFile>().forEach(manager::closeFile)
        }
    }

    private fun descendants(component: java.awt.Component): List<java.awt.Component> =
        listOf(component) + if (component is java.awt.Container) component.components.flatMap(::descendants) else emptyList()
}
