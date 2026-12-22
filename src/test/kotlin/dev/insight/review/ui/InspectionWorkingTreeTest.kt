package dev.insight.review.ui

import com.intellij.codeInsight.CodeSmellInfo
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CodeFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

class InspectionWorkingTreeTest : BasePlatformTestCase() {
    fun testWorkingTreeFilesAreFoundByAbsolutePathAndFoldersAndGonePathsAreNot() {
        val directory = Files.createTempDirectory("insight-inspect")
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            Files.writeString(directory.resolve("A.kt"), "fun a() = 1\n")
            Files.createDirectory(directory.resolve("folder"))
            val sources = listOf("A.kt", "folder", "Gone.kt").map { CodeFile(it, directory.resolve(it).toString(), "") }

            val result = AtomicReference<Result<Map<String, VirtualFile?>>>()
            scope.launch { result.set(runCatching { findWorkingTreeFiles(sources).mapKeys { it.key.path } }) }
            PlatformTestUtil.waitWithEventsDispatching("Files should be found", { result.get() != null }, 20)

            val found = result.get().getOrThrow()
            assertEquals(listOf("A.kt", "folder", "Gone.kt"), found.keys.toList())
            assertEquals("A.kt", found.getValue("A.kt")?.name)
            assertNull(found.getValue("folder"))
            assertNull(found.getValue("Gone.kt"))
        } finally {
            scope.cancel()
            directory.toFile().deleteRecursively()
        }
    }

    fun testASmellBecomesAOneBasedProblemRelativeToTheProjectRoot() {
        val document = EditorFactory.getInstance().createDocument("first\nsecond line\n")
        val smell = CodeSmellInfo(document, "Unused", TextRange(13, 17), HighlightSeverity.WARNING)

        assertEquals(
            InspectionProblem("src/A.kt", 2, 8, "WARNING", "Unused"),
            inspectionProblem(smell, "/repo/src/A.kt", listOf("/repo")),
        )
        assertEquals("?", inspectionProblem(smell, null, listOf("/repo")).path)
    }
}
