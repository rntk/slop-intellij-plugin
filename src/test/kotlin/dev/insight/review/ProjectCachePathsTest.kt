package dev.insight.review

import com.intellij.openapi.application.PathManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.canvas.CanvasSessionStore
import java.nio.file.Path

@Suppress("ktlint:standard:function-naming")
class ProjectCachePathsTest : BasePlatformTestCase() {
    fun `test project review cache and canvas sessions resolve under IDE system directory`() {
        val systemRoot = Path.of(PathManager.getSystemPath(), "insight", project.locationHash).toAbsolutePath().normalize()
        val reviewDirectory =
            ReviewDiskCache
                .forProject(project)
                .directory
                .toAbsolutePath()
                .normalize()
        val canvasDirectory =
            CanvasSessionStore
                .forProject(project)!!
                .directory
                .toAbsolutePath()
                .normalize()

        assertEquals(systemRoot.resolve(ReviewDiskCache.DIRECTORY), reviewDirectory)
        assertEquals(systemRoot.resolve(CanvasSessionStore.DIRECTORY), canvasDirectory)

        val basePath = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }
        if (basePath != null) {
            assertFalse(reviewDirectory.startsWith(basePath))
            assertFalse(canvasDirectory.startsWith(basePath))
        }
    }
}
