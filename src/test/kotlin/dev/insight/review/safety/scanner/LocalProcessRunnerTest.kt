package dev.insight.review.safety.scanner

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class LocalProcessRunnerTest {
    @get:Rule val folder = TemporaryFolder()

    private val runner = LocalProcessRunner()

    @Before
    fun needsShell() = assumeTrue(findExecutable("sh") != null)

    private fun spec(
        script: String,
        timeout: Int = 30,
        limit: Int = 1_000_000,
    ) = ProcessSpec(listOf(findExecutable("sh").toString(), "-c", script), folder.root.toPath(), timeout, limit)

    /** A killed process can stay as a zombie until it is reaped, which `ps` state shows. */
    private fun running(pidFile: Path): Boolean {
        val stat = Path.of("/proc/${Files.readString(pidFile).trim()}/stat")
        return Files.exists(stat) && Files.readString(stat).substringAfterLast(") ").first() != 'Z'
    }

    private suspend fun awaitDeath(pidFile: Path) = withTimeout(5_000) { while (running(pidFile)) delay(20) }

    @Test
    fun capturesBothStreamsAndCapsThem() =
        runBlocking {
            val outcome = runner.run(spec("head -c 300000 /dev/zero | tr '\\0' a; echo err >&2; exit 3", limit = 100))
            assertEquals(3, outcome.exitCode)
            assertEquals("a".repeat(100), outcome.stdout)
            assertTrue(outcome.stdoutTruncated)
            assertEquals("err\n", outcome.stderr)
        }

    @Test
    fun timeoutKillsTheTree() =
        runBlocking {
            val pid = folder.root.toPath().resolve("pid")
            val outcome = runner.run(spec("sleep 60 & echo $! > pid; wait", timeout = 1))
            assertTrue(outcome.timedOut)
            assertNull(outcome.exitCode)
            awaitDeath(pid)
        }

    @Test
    fun cancellationKillsTheTree() =
        runBlocking {
            val pid = folder.root.toPath().resolve("pid")
            val job = async(Dispatchers.Default) { runner.run(spec("sleep 60 & echo $! > pid; wait")) }
            withTimeout(5_000) { while (!Files.exists(pid) || Files.size(pid) == 0L) delay(20) }
            job.cancelAndJoin()
            awaitDeath(pid)
        }

    @Test
    fun findsOnlyAbsoluteExecutables() {
        assertNotNull(findExecutable("sh"))
        assertNull(findExecutable("bin/sh", "/"))
        assertNull(findExecutable("sh", "."))
        assertNull(findExecutable("no-such-tool-here"))
    }
}
