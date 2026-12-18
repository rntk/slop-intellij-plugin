package dev.insight.context

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.EscapingProject
import dev.insight.core.readSynchronously

/** A selection in the project view never reads files outside the project directory or credentials into a pick. */
class IdeSelectionPicksSandboxTest : BasePlatformTestCase() {
    private lateinit var disk: EscapingProject

    override fun setUp() {
        super.setUp()
        disk = EscapingProject(module)
    }

    override fun tearDown() {
        try {
            if (::disk.isInitialized) disk.dispose()
        } finally {
            super.tearDown()
        }
    }

    private fun pick(vararg paths: String) =
        readSynchronously {
            multiFilePick(project, paths.map { if (it.isEmpty()) disk.root else disk.file(it) }, disk.sandbox(project))
        }

    fun `test a selected folder lists only files the sandbox allows`() {
        val pick = pick("")!!

        assertEquals(
            listOf("A.kt", "B.kt"),
            pick.candidates
                .first()
                .files
                .map { it.substringAfterLast('/') }
                .sorted(),
        )
        for (scope in pick.candidates) {
            for (secret in EscapingProject.SECRETS) assertFalse(scope.label, scope.text.contains(secret))
        }
    }

    fun `test selected links and credential files give no pick`() {
        assertNull(pick("app/leak.txt", "leak-dir", ".env", "keys/id_rsa", "app/key-alias.txt"))
    }

    fun `test standalone diff rejects a withheld source on either side with the caret in the allowed source`() {
        val factory = DiffContentFactory.getInstance()
        val allowed = factory.createDocument(project, disk.file("app/A.kt"))!!
        val editorFactory = EditorFactory.getInstance()
        val editor = editorFactory.createEditor(allowed.document, project)
        try {
            val event = TestActionEvent.createTestEvent()
            val sandbox = disk.sandbox(project)
            val other = factory.createDocument(project, disk.file("app/B.kt"))!!
            val allowedRequest = SimpleDiffRequest("Allowed", other, allowed, "Before", "After")
            val allowedPick = captureStandaloneDiffPick(project, event, editor, allowedRequest, sandbox) { null }!!.invoke()!!
            val allowedSummary = allowedPick.data[EDITOR_DIFF_SUMMARY]!!.reviewFile()
            assertEquals(other.document.text, allowedSummary.before)
            assertEquals(allowed.document.text, allowedSummary.after)

            val documentManager = FileDocumentManager.getInstance()
            val snapshotFile = LightVirtualFile("snapshot.txt", "historical snapshot")
            val snapshot = documentManager.getDocument(snapshotFile)!!
            assertSame(snapshotFile, documentManager.getFile(snapshot))
            assertFalse(snapshotFile.isInLocalFileSystem)
            val deniedFile = disk.file(".env")
            val deniedSnapshot = factory.create(project, snapshot, deniedFile)
            assertSame(deniedFile, deniedSnapshot.highlightFile)

            val deniedContents =
                listOf("app/leak.txt", ".env", "app/key-alias.txt")
                    .map { factory.createDocument(project, disk.file(it))!! } + deniedSnapshot
            for (denied in deniedContents) {
                val leftDenied = SimpleDiffRequest("Left withheld", denied, allowed, "Before", "After")
                val rightDenied = SimpleDiffRequest("Right withheld", allowed, denied, "Before", "After")
                for (request in listOf(leftDenied, rightDenied)) {
                    val prepare =
                        captureStandaloneDiffPick(
                            project,
                            event,
                            editor,
                            request,
                            sandbox,
                        ) { { error("Withheld diff must not build a pick from the active editor") } }
                    assertNull("${denied.highlightFile} in ${request.title}", prepare?.invoke())
                }
            }
        } finally {
            editorFactory.releaseEditor(editor)
        }
    }
}
