package dev.insight.diff

import com.intellij.openapi.application.EDT
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.diff.git.GitReviewDiffProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class GitMetricTrendPlatformTest : BasePlatformTestCase() {
    private lateinit var directory: Path
    private lateinit var root: VirtualFile
    private lateinit var scope: CoroutineScope
    private var previousMappings: List<VcsDirectoryMapping>? = null
    private var contentRoot: VirtualFile? = null

    override fun setUp() {
        super.setUp()
        assumeTrue("git is not on PATH", gitAvailable())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        directory = Files.createTempDirectory("insight-trend-git")
        git("init", "-b", "main")
        git("config", "user.email", "trend-test@example.com")
        git("config", "user.name", "Trend Test")
        git("config", "commit.gpgsign", "false")

        // Commit 0 (baseline before range)
        write(
            "Calc.kt",
            """
            fun calc(x: Int): Int {
                return x + 1
            }
            """.trimIndent() + "\n",
        )
        write("README.md", "# Docs\n")
        git("add", ".")
        git("commit", "-m", "baseline")

        // Commit 1: increase complexity and branches in Calc.kt
        write(
            "Calc.kt",
            """
            fun calc(x: Int): Int {
                if (x > 10 && x < 20) return 1
                for (i in 0 until x) {
                    if (i == 5) return i
                }
                return x + 1
            }
            """.trimIndent() + "\n",
        )
        git("add", ".")
        git("commit", "-m", "add branches and loop")

        // Commit 2: add Helper.kt and rename Calc.kt -> Engine.kt
        git("mv", "Calc.kt", "Engine.kt")
        write(
            "Helper.kt",
            """
            fun helper(flag: Boolean): Int {
                return if (flag) 1 else 0
            }
            """.trimIndent() + "\n",
        )
        git("add", ".")
        git("commit", "-m", "rename Calc and add Helper")

        // Commit 3: simplify Engine.kt and delete Helper.kt
        write(
            "Engine.kt",
            """
            fun calc(x: Int): Int = x * 2
            """.trimIndent() + "\n",
        )
        git("rm", "Helper.kt")
        git("add", ".")
        git("commit", "-m", "simplify Engine and remove Helper")

        root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(directory)!!
        root.refresh(false, true)
        PsiTestUtil.addContentRoot(module, root)
        contentRoot = root
        val vcs = ProjectLevelVcsManager.getInstance(project)
        previousMappings = vcs.directoryMappings
        vcs.setDirectoryMappings(listOf(VcsDirectoryMapping(root.path, "Git")))
        await { withContext(Dispatchers.IO) { GitReviewDiffProvider().repositories(project) } }
    }

    override fun tearDown() {
        try {
            if (::scope.isInitialized) scope.cancel()
            previousMappings?.let { ProjectLevelVcsManager.getInstance(project).setDirectoryMappings(it) }
            contentRoot?.let { root ->
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
                }
            }
            if (::directory.isInitialized) directory.toFile().deleteRecursively()
            if (previousMappings != null) {
                VcsDirtyScopeManager.getInstance(project).markEverythingDirty()
                var updated = false
                ChangeListManager.getInstance(project).invokeAfterUpdate(true) { updated = true }
                PlatformTestUtil.waitWithEventsDispatching("Git fixture changes should be cleared", { updated }, 10)
            }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testCommitRangeHistoryAndLoadMetricTrendAcrossRealCommits() {
        val provider = GitReviewDiffProvider()
        val fullHistory =
            await {
                withContext(Dispatchers.IO) {
                    provider.commitRangeHistory(project, root.path, "HEAD~3..HEAD")!!
                }
            }
        assertFalse(fullHistory.truncated)
        assertEquals(3, fullHistory.commits.size)
        assertNotNull(fullHistory.baselineHash)
        assertEquals("baseline", fullHistory.baselineSubject)
        assertEquals(
            listOf("add branches and loop", "rename Calc and add Helper", "simplify Engine and remove Helper"),
            fullHistory.commits.map { it.subject },
        )

        val truncatedHistory =
            await {
                withContext(Dispatchers.IO) {
                    provider.commitRangeHistory(project, root.path, "HEAD~3..HEAD", maxCommits = 2)!!
                }
            }
        assertTrue(truncatedHistory.truncated)
        assertEquals(2, truncatedHistory.commits.size)
        assertEquals(
            listOf("rename Calc and add Helper", "simplify Engine and remove Helper"),
            truncatedHistory.commits.map { it.subject },
        )

        assertNull(provider.readFileAtRevision(project, root.path, "HEAD", "missing.kt"))
        assertNotNull(provider.readFileAtRevision(project, root.path, "HEAD", "Engine.kt"))

        val trend = await { loadMetricTrend(project, root.path, "HEAD~3..HEAD") }
        assertEquals(4, trend.points.size)
        assertTrue(trend.points[0].isBaseline)
        val c0 = trend.points[0].value(Metric.CYCLOMATIC)
        val c1 = trend.points[1].value(Metric.CYCLOMATIC)
        val c2 = trend.points[2].value(Metric.CYCLOMATIC)
        val c3 = trend.points[3].value(Metric.CYCLOMATIC)

        assertEquals(1, c0)
        assertTrue("c1 ($c1) should exceed baseline ($c0)", c1 > c0)
        assertTrue("c2 ($c2) should include Helper.kt over c1 ($c1)", c2 > c1)
        assertEquals(1, c3)
        assertEquals(0, trend.points[0].value(Metric.BRANCHES))
        assertEquals(2, trend.points[1].value(Metric.BRANCHES))
        assertEquals(0, trend.points[3].value(Metric.BRANCHES))
        assertTrue(trend.points[1].value(Metric.CODE_LINES) > trend.points[3].value(Metric.CODE_LINES))
    }

    private fun <T> await(block: suspend () -> T): T {
        var result: Result<T>? = null
        scope.launch { result = runCatching { block() } }
        PlatformTestUtil.waitWithEventsDispatching("Git metric trend work should finish", { result != null }, 30)
        return result!!.getOrThrow()
    }

    private fun write(
        path: String,
        text: String,
    ) {
        Files.writeString(directory.resolve(path), text)
    }

    private fun git(vararg args: String): String {
        val outputFile = Files.createTempFile("insight-trend-git-output", ".log")
        try {
            val process =
                ProcessBuilder(listOf("git", "-C", directory.toString()) + args)
                    .redirectErrorStream(true)
                    .redirectOutput(outputFile.toFile())
                    .start()
            try {
                assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(10, TimeUnit.SECONDS))
                val output = Files.readString(outputFile)
                assertEquals(output, 0, process.exitValue())
                return output.trim()
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            Files.deleteIfExists(outputFile)
        }
    }

    private companion object {
        fun gitAvailable(): Boolean =
            try {
                val process =
                    ProcessBuilder(
                        "git",
                        "--version",
                    ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
            } catch (_: java.io.IOException) {
                false
            }
    }
}
