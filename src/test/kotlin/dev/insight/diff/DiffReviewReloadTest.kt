package dev.insight.diff

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ex.DocumentEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vcs.changes.CurrentContentRevision
import com.intellij.openapi.vcs.history.VcsRevisionNumber
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.vcsUtil.VcsUtil
import dev.insight.agent.EscapingProject
import dev.insight.agent.SourceSide
import dev.insight.review.ReviewSourceRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files

/** A reload reads only files whose revisions or working-tree version moved. */
class DiffReviewReloadTest : BasePlatformTestCase() {
    private lateinit var disk: EscapingProject
    private val memo = ReviewReadMemo()
    private var reads = 0
    private var commit = "a".repeat(40)
    private var batchSizeCalls = 0
    private var singleSizeCalls = 0
    private var reportedSize: Long? = null
    private var committedText: String? = null
    private var duringRead: () -> Unit = {}
    private var extraPaths: List<String> = emptyList()

    override fun setUp() {
        super.setUp()
        disk = EscapingProject(module)
        ExtensionTestUtil.maskExtensions(
            ReviewDiffProvider.EP_NAME,
            listOf(
                object : ReviewDiffProvider {
                    override suspend fun repositories(project: Project) = emptyList<ReviewRepository>()

                    override fun changes(
                        project: Project,
                        request: ReviewDiffRequest,
                    ): ReviewChanges {
                        val filePaths =
                            listOf(path) +
                                extraPaths.map { VcsUtil.getFilePath(disk.directory.resolve(it).toFile(), false) }
                        return ReviewChanges(
                            filePaths.map { Change(Committed(commit, it), CurrentContentRevision(it)) },
                            ReviewComparison(request, "base", null),
                            emptyList(),
                        )
                    }

                    override fun revisionSize(
                        project: Project,
                        revision: ContentRevision,
                    ): Long? {
                        singleSizeCalls++
                        return reportedSize
                    }

                    override fun revisionSizes(
                        project: Project,
                        revisions: Collection<ContentRevision>,
                    ): Map<ContentRevision, Long> {
                        batchSizeCalls++
                        val size = reportedSize ?: return emptyMap()
                        return revisions.associateWith { size }
                    }
                },
            ),
            testRootDisposable,
        )
    }

    override fun tearDown() {
        try {
            if (::disk.isInitialized) disk.dispose()
        } finally {
            super.tearDown()
        }
    }

    private val path: FilePath get() = VcsUtil.getFilePath(disk.directory.resolve("app/A.kt").toFile(), false)

    private inner class Committed(
        private val number: String,
        private val filePath: FilePath = path,
    ) : ContentRevision {
        override fun getFile() = filePath

        override fun getRevisionNumber() =
            object : VcsRevisionNumber {
                override fun asString() = number

                override fun compareTo(other: VcsRevisionNumber) = number.compareTo(other.asString())
            }

        override fun getContent(): String {
            reads++
            duringRead()
            return committedText ?: "old $number\n"
        }
    }

    private fun load(
        previous: ReviewSnapshot?,
        maxTotalText: Long = 1_000_000,
    ): ReviewSnapshot {
        val request = ReviewDiffRequest(ReviewDiffMode.WORKING_TREE, disk.root.path, "main")
        val coroutines = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        var result: Result<ReviewSnapshot>? = null
        coroutines.launch {
            result =
                runCatching {
                    withContext(Dispatchers.IO) {
                        DiffReviewLoader(project, disk.sandbox(project), maxTotalText)
                            .load(emptySet(), request, previous?.files.orEmpty(), memo)
                    }
                }
        }
        try {
            PlatformTestUtil.waitWithEventsDispatching("Diff should load", { result != null }, 20)
            return result!!.getOrThrow()
        } finally {
            coroutines.cancel()
        }
    }

    fun testUnchangedFileIsNotReadAgain() {
        val first = load(null)
        assertEquals(1, reads)
        val second = load(first)
        assertEquals(1, reads)
        assertSame(first.files.single(), second.files.single())
        // Without the earlier files there is nothing to reuse.
        assertEquals(first.files, load(null).files)
        assertEquals(2, reads)
    }

    fun testEditsAndMovedRevisionsAreRead() {
        val virtual = path.virtualFile!!
        val first = load(null)

        Files.writeString(disk.directory.resolve("app/A.kt"), "fun a() = 22\n")
        virtual.refresh(false, false)
        val outside = load(first)
        assertEquals("fun a() = 22\n", outside.files.single().after)

        val document = FileDocumentManager.getInstance().getDocument(virtual)!!
        WriteCommandAction.runWriteCommandAction(project) { document.setText("fun a() = 33\n") }
        val unsaved = load(outside)
        assertEquals("fun a() = 33\n", unsaved.files.single().after)
        WriteCommandAction.runWriteCommandAction(project) { document.setText("fun a() = 44\n") }
        val again = load(unsaved)
        assertEquals("fun a() = 44\n", again.files.single().after)

        commit = "b".repeat(40)
        assertEquals("old $commit\n", load(again).files.single().before)
    }

    fun testEditMadeDuringTheReadAndThenUndoneIsNotKept() {
        val document = FileDocumentManager.getInstance().getDocument(path.virtualFile!!)!! as DocumentEx
        val original = document.text
        val stamp = document.modificationStamp

        fun write(text: String) = WriteCommandAction.runWriteCommandAction(project) { document.setText(text) }
        duringRead = { ApplicationManager.getApplication().invokeAndWait { write("fun a() = 66\n") } }
        val edited = load(null)
        assertEquals("fun a() = 66\n", edited.files.single().after)

        duringRead = {}
        // Undo restores the stamp along with the text.
        write(original)
        WriteCommandAction.runWriteCommandAction(project) { document.setModificationStamp(stamp) }
        assertEquals(original, load(edited).files.single().after)
    }

    fun testUnsavedEditsOfAnOversizedDocumentChangeTheFingerprint() {
        val virtual = path.virtualFile!!
        val document = FileDocumentManager.getInstance().getDocument(virtual)!!
        val change = Change(null, CurrentContentRevision(path))

        fun review() = reviewFilesOfChanges(project, listOf(change), disk.sandbox(project)).single()

        fun edit(text: String) = WriteCommandAction.runWriteCommandAction(project) { document.setText(text) }
        edit("// filler\n".repeat(110_000))
        val picked = review()
        val loaded = load(null).files.single()
        assertNull(picked.after)
        assertNull(loaded.after)

        edit("// edited\n".repeat(110_000))
        assertFalse(picked.fingerprint == review().fingerprint)
        assertFalse(loaded.fingerprint == load(null).files.single().fingerprint)
    }

    fun testFileOverTheTextBudgetKeepsOnlyItsPatch() {
        val full = load(null).files.single()
        assertFalse(full.textOmitted)

        val limited = load(null, maxTotalText = 10)
        val file = limited.files.single()
        assertTrue(file.textOmitted)
        assertNull(file.before)
        assertNull(file.after)
        assertEquals(full.patch, file.patch)
        // Results that read the full text must not be reused for the patch-only file.
        assertFalse(full.fingerprint == file.fingerprint)

        val before = reads
        assertSame(file, load(limited, maxTotalText = 10).files.single())
        assertEquals("A patch-only file is remembered too", before, reads)
        assertEquals("Text comes back once it fits", full, load(limited).files.single())
        assertEquals(before + 1, reads)
    }

    fun testLosingAndRegainingFullTextKeepsNotesTabsAndMarks() {
        val full = load(null)
        val limited = load(full, maxTotalText = 10)
        val file = full.files.single()
        val state = DiffReviewState()
        state.update(full)
        state.addNote(state.revision, listOf(file.path), "Keep me.")
        state.showDiff(file.path)
        state.showSource(state.revision, ReviewSourceRange(file.path, 1, 1, SourceSide.AFTER))
        state.setReviewedPaths(listOf(file.path), true)

        for (snapshot in listOf(limited, full)) {
            state.update(snapshot)
            assertEquals(1, state.notes.size)
            assertEquals(1, state.sources.size)
            assertSame(snapshot.files.single(), state.diffs.single())
            assertTrue(state.reviewed.isReviewed(file.path))
        }
    }

    fun testMultibyteTextWithinTheCharacterLimitIsReviewed() {
        val text = "\u4e2d".repeat(400_000) + "\n"
        committedText = text
        reportedSize = text.toByteArray().size.toLong()
        Files.writeString(disk.directory.resolve("app/A.kt"), text + "x\n")
        path.virtualFile!!.refresh(false, false)
        val file = load(null, maxTotalText = 10_000_000).files.single()
        assertEquals(text, file.before)
        assertEquals(text + "x\n", file.after)

        val change = Change(Committed(commit), CurrentContentRevision(path))
        assertEquals(text, reviewFilesOfChanges(project, listOf(change), disk.sandbox(project)).single().before)
    }

    fun testRevisionsWithoutACommitHashAreAlwaysRead() {
        commit = "1"
        load(load(null))
        assertEquals(2, reads)
    }

    fun testUnsavedTextIsReviewedWhenTheFileOnDiskIsTooLarge() {
        val virtual = path.virtualFile!!
        Files.writeString(disk.directory.resolve("app/A.kt"), "// filler\n".repeat(110_000))
        virtual.refresh(false, false)
        val change = Change(null, CurrentContentRevision(path))

        fun review() = reviewFilesOfChanges(project, listOf(change), disk.sandbox(project)).single()
        assertNull(review().after)
        assertNull(load(null).files.single().after)

        val document = FileDocumentManager.getInstance().getDocument(virtual)!!
        WriteCommandAction.runWriteCommandAction(project) { document.setText("fun a() = 55\n") }
        assertEquals("fun a() = 55\n", review().after)
        assertEquals("fun a() = 55\n", load(null).files.single().after)
    }

    fun testRevisionSizesAreBatchedOncePerLoadAndSkippedOnNoOpReload() {
        Files.writeString(disk.directory.resolve("app/B.kt"), "fun b() = 1\n")
        Files.writeString(disk.directory.resolve("app/C.kt"), "fun c() = 2\n")
        disk.root.refresh(false, true)
        extraPaths = listOf("app/B.kt", "app/C.kt")
        reportedSize = 10L
        batchSizeCalls = 0
        singleSizeCalls = 0

        val first = load(null)
        assertEquals(3, first.files.size)
        assertEquals(1, batchSizeCalls)
        assertEquals(0, singleSizeCalls)

        // No-op reload with memo must not call revisionSizes or revisionSize.
        batchSizeCalls = 0
        singleSizeCalls = 0
        load(first)
        assertEquals(0, batchSizeCalls)
        assertEquals(0, singleSizeCalls)
    }

    fun testOversizedCommittedRevisionIsSkippedWithoutReadingContent() {
        reportedSize = 5_000_000L
        reads = 0
        val file = load(null).files.single()
        assertEquals(0, reads)
        assertNull(file.before)
    }
}
