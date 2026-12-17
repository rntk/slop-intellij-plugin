package dev.insight.review.ui

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.EscapingProject
import dev.insight.codereview.CodeFile
import dev.insight.review.ReviewSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

class InspectionFilesSandboxTest : BasePlatformTestCase() {
    fun testPreparationDistinguishesMissingFilesFromWithheldFiles() {
        val disk = EscapingProject(module)
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val found =
                listOf("app/A.kt", "app/B.kt", ".env", "app/Gone.kt").associate { path ->
                    val source: ReviewSource = CodeFile(path, disk.directory.resolve(path).toString(), "")
                    source to if (path == "app/Gone.kt") null else disk.file(path)
                }
            Files.delete(disk.directory.resolve("app/B.kt"))
            Files.createSymbolicLink(disk.directory.resolve("app/B.kt"), Path.of("../../outside/secret.txt"))

            // The refreshed VFS snapshot predates the symlink swap. Use the current location on disk.
            val result = AtomicReference<Result<PreparedInspectionFiles>>()
            scope.launch { result.set(runCatching { prepareInspectionFiles(disk.sandbox(project), found) }) }
            PlatformTestUtil.waitWithEventsDispatching("Inspection preparation should finish", { result.get() != null }, 20)

            val prepared = result.get().getOrThrow()
            assertEquals(listOf("app/A.kt"), prepared.allowed.keys.map { it.path })
            assertEquals(listOf("app/Gone.kt"), prepared.missing)
            assertEquals(listOf("app/B.kt", ".env"), prepared.withheld)
        } finally {
            scope.cancel()
            disk.dispose()
        }
    }
}
