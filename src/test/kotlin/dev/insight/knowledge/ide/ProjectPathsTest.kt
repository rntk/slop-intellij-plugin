package dev.insight.knowledge.ide

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectPathsTest {
    @Test
    fun relativeToRootsStripsMatchingRootWithSeparatorsAndTrailingSlashes() {
        val roots = listOf("/repo/", "C:\\other\\")
        assertEquals("src/App.kt", ProjectPaths.relativeToRoots("/repo/src/App.kt", roots))
        assertEquals("lib/Util.kt", ProjectPaths.relativeToRoots("C:\\other\\lib\\Util.kt", roots))
        assertEquals("", ProjectPaths.relativeToRoots("/repo", roots))
    }

    @Test
    fun relativeToRootsDoesNotStripSiblingPrefixOrEmptyRoot() {
        val roots = listOf("/repo", "", "/")
        assertEquals("/repo2/a.kt", ProjectPaths.relativeToRoots("/repo2/a.kt", roots))
        assertEquals("/outside/a.kt", ProjectPaths.relativeToRoots("/outside/a.kt", roots))
    }

    @Test
    fun resolveInRootsExpandsRelativePathsAcrossAllRootsAndDeduplicates() {
        val resolved = ProjectPaths.resolveInRoots("src/../src/Main.kt", listOf("/repo-a/", "/repo-b", "/repo-a", "/"))
        assertEquals(listOf("/repo-a/src/Main.kt", "/repo-b/src/Main.kt"), resolved)
    }

    @Test
    fun resolveInRootsKeepsAbsolutePathsAndRejectsBlank() {
        assertEquals(listOf("/abs/file.kt"), ProjectPaths.resolveInRoots("/abs/./file.kt", listOf("/repo")))
        assertEquals(emptyList<String>(), ProjectPaths.resolveInRoots("   ", listOf("/repo")))
    }
}
