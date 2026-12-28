package dev.insight.codereview

import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.coroutines.ContinuationInterceptor

class DeepTopicsControllerTest {
    private val fileA = codeFile("A.txt", "alpha\nbeta")
    private val fileB = codeFile("B.txt", "gamma\ndelta")
    private val saved = HashMap<String, DeepTopicFileEntries>()
    private val index =
        DeepTopicsIndexCore(load = { saved[it] }, save = { path, value ->
            if (value == null) saved.remove(path) else saved[path] = value
        })
    private val answer: CompletionFn = { Completion("""{"topic":"Storage > Loading","reason":"Loads the data."}""") }

    private class Display : DeepTopicsDisplay {
        var renders = 0
        var changes = 0
        var units: List<DeepTopicSource> = emptyList()

        override fun unitsReplaced(units: List<DeepTopicSource>) {
            this.units = units
        }

        override fun render() {
            renders++
        }

        override fun topicsChanged() {
            changes++
        }
    }

    /** Splits files without PSI, once [gate] opens for the files asked for. */
    private class Host(
        val gate: suspend (List<CodeFile>) -> Unit = {},
    ) : DeepTopicsHost {
        val refreshed = mutableListOf<Set<String>>()

        override suspend fun extract(
            files: List<CodeFile>,
            targetLines: IntRange?,
            targetName: String?,
        ): DeepTopicExtraction {
            gate(files)
            val extractions = files.map { deepTopicExtraction(it, null, targetLines, targetName) }
            return DeepTopicExtraction(
                extractions.flatMap { it.units },
                extractions.flatMap { it.fileUnits.entries }.associate { it.key to it.value },
                emptySet(),
            )
        }

        override suspend fun withProgress(
            title: String,
            work: suspend (report: (fraction: Double, text: String) -> Unit) -> Unit,
        ) = work { _, _ -> }

        override fun refreshEditors(paths: Set<String>) {
            refreshed += paths
        }
    }

    private val display = Display()

    private fun CoroutineScope.controller(
        host: DeepTopicsHost? = null,
        completion: suspend () -> CompletionFn? = { answer },
    ): DeepTopicsController {
        val scope = this
        return DeepTopicsController(
            host,
            { scope },
            coroutineContext[ContinuationInterceptor]!!,
            completion,
            { emptyList() },
            index,
            { 32_000 },
            { Prompts.BUNDLED },
            summaryCache = null,
            display,
        )
    }

    private fun DeepTopicsController.show(
        vararg files: CodeFile,
        live: Boolean = true,
    ) = updateFiles(files.toList(), "Scope", null, null, live)

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) yield()
    }

    @Test
    fun `classifying labels every atom and saves it for the next controller`() =
        runBlockingWithTimeout {
            val controller = controller()
            controller.show(fileA)
            assertTrue(controller.content()!!.canRun)

            controller.classifyOrStop()
            assertTrue(controller.isClassifying)
            assertFalse(controller.content()!!.canRun)
            until { !controller.isClassifying }

            assertTrue(controller.state.topics!!.complete)
            assertEquals(
                setOf("Loads the data."),
                controller.state.reasons.values
                    .toSet(),
            )
            assertNull(controller.status)
            val reopened = controller()
            reopened.show(fileA)
            assertEquals(controller.state.topics!!.labels, reopened.state.topics!!.labels)
        }

    @Test
    fun `stopping a run leaves nothing to a late answer`() =
        runBlockingWithTimeout {
            val asked = CompletableDeferred<Unit>()
            val controller =
                controller {
                    {
                        asked.complete(Unit)
                        awaitCancellation()
                    }
                }
            controller.show(fileA)
            controller.classifyOrStop()
            asked.await()

            controller.classifyOrStop()

            assertFalse(controller.isClassifying)
            assertEquals("Stopped. Classify again to continue.", controller.status)
            val renders = display.renders
            repeat(20) { yield() }
            assertEquals(renders, display.renders)
            assertTrue(
                controller.state.topics!!
                    .labels
                    .isEmpty(),
            )
        }

    @Test
    fun `a run cancelled before it began says so and draws its end once`() =
        runBlockingWithTimeout {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val controller = scope.controller { error("must not be asked") }
            controller.show(fileA)
            controller.classifyOrStop()
            assertFalse(controller.content()!!.canRun)
            val renders = display.renders

            scope.cancel()
            repeat(20) { yield() }

            assertEquals("Stopped. Classify again to continue.", controller.status)
            assertEquals(renders + 1, display.renders)
            assertTrue(controller.content()!!.canRun)
        }

    @Test
    fun `a model that turns out unusable after the run was stopped does not replace the stopped status`() {
        for (failing in listOf(true, false)) {
            for (abandoned in listOf(true, false)) {
                runBlockingWithTimeout {
                    val scope = CoroutineScope(coroutineContext + SupervisorJob())
                    val asked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val controller =
                        scope.controller {
                            asked.complete(Unit)
                            // Ignores that it was cancelled, as a blocking read of the settings would.
                            withContext(NonCancellable) { release.await() }
                            if (failing) error("bad key")
                            null
                        }
                    controller.show(fileA)
                    controller.classifyOrStop()
                    asked.await()

                    // Cancelling from outside keeps the run current; stopping it here abandons it.
                    if (abandoned) controller.classifyOrStop() else scope.cancel()
                    release.complete(Unit)
                    repeat(20) { yield() }

                    assertEquals("Stopped. Classify again to continue.", controller.status)
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun `changed files stop a run and say so`() =
        runBlockingWithTimeout {
            val controller = controller { awaitCancellation() }
            controller.show(fileA)
            controller.classifyOrStop()

            controller.show(fileB)

            assertFalse(controller.isClassifying)
            assertEquals("Stopped because the files changed. Classify again to continue.", controller.status)
            assertEquals(listOf("B.txt"), display.units.map { it.filePath }.distinct())
        }

    @Test
    fun `a model that is missing or broken is reported and the run ends`() =
        runBlockingWithTimeout {
            val missing = controller { null }
            missing.show(fileA)
            missing.classifyOrStop()
            until { !missing.isClassifying }
            assertEquals("No model is configured. Set one up in Insight Chat settings.", missing.status)

            val broken = controller { error("bad key") }
            broken.show(fileA)
            broken.classifyOrStop()
            until { !broken.isClassifying }
            assertTrue(broken.status, "bad key" in broken.status!!)
            assertTrue(saved.isEmpty())
        }

    @Test
    fun `only the latest extraction is shown`() =
        runBlockingWithTimeout {
            val gate = CompletableDeferred<Unit>()
            val controller = controller(Host { if (it.single() === fileA) gate.await() })
            controller.show(fileA)
            assertNull(controller.content())
            assertEquals("Scope · Extracting PSI symbols…", controller.statusLine)

            controller.show(fileB)
            gate.complete(Unit)
            until { display.changes > 0 }
            repeat(20) { yield() }

            assertEquals(1, display.changes)
            assertEquals(listOf("B.txt"), display.units.map { it.filePath }.distinct())
            assertNull(controller.placeholder)
        }

    @Test
    fun `a failed extraction is reported and tried again for the same files`() =
        runBlockingWithTimeout {
            var fail = true
            val controller = controller(Host { if (fail) error("no PSI") })
            controller.show(fileA)
            until { "no PSI" in controller.placeholder.orEmpty() }

            fail = false
            controller.show(fileA)
            until { controller.content() != null }
            assertNull(controller.placeholder)
        }

    @Test
    fun `stopping an extraction lets the same files be extracted again`() =
        runBlockingWithTimeout {
            var extractions = 0
            val controller =
                controller(
                    Host {
                        extractions++
                        if (extractions == 1) awaitCancellation()
                    },
                )
            controller.show(fileA)
            until { extractions == 1 }
            controller.stop()
            controller.show(fileA)
            until { controller.content() != null }
            assertEquals(2, extractions)

            // Shown already: not extracted again.
            controller.show(fileA)
            repeat(20) { yield() }
            assertEquals(2, extractions)
        }

    @Test
    fun `no files is a result and an error is not`() =
        runBlockingWithTimeout {
            val controller = controller()
            controller.show(fileA)

            controller.show()
            assertNotNull(controller.content())
            assertNull(controller.placeholder)
            assertEquals(2, display.changes)

            controller.show(fileA)
            controller.setError("Gone.")
            assertNull(controller.content())
            assertEquals("Gone.", controller.placeholder)
            assertTrue(
                controller.state.units.all
                    .isEmpty(),
            )
        }

    @Test
    fun `clearing forgets the saved topics and blocks a run until it is done`() =
        runBlockingWithTimeout {
            val disk = File.createTempFile("deep-topics", ".txt").apply { deleteOnExit() }
            disk.writeText("alpha\nbeta")
            val file = CodeFile("A.txt", disk.path, "alpha\nbeta")
            val host = Host()
            val controller = controller(host)
            controller.show(file)
            until { controller.content() != null }
            controller.classifyOrStop()
            until { !controller.isClassifying }
            assertEquals(setOf(disk.path), saved.keys)
            assertEquals(setOf(disk.path), host.refreshed.last())

            controller.clearTopics()
            controller.classifyOrStop()
            assertFalse("Classifying waits for the removal", controller.isClassifying)
            until { controller.content()!!.canRun }

            assertTrue(saved.isEmpty())
            assertTrue(
                controller.state.topics!!
                    .labels
                    .isEmpty(),
            )
        }

    @Test
    fun `files that are not the current checkout never change the project's topics`() =
        runBlockingWithTimeout {
            val controller = controller()
            controller.show(fileA, live = false)
            controller.classifyOrStop()
            until { !controller.isClassifying }
            assertTrue(controller.state.topics!!.complete)
            assertTrue(saved.isEmpty())

            controller.onIndexCleared()
            assertTrue(controller.state.topics!!.complete)

            controller.show(fileA)
            assertTrue(
                controller.state.topics!!
                    .labels
                    .isEmpty(),
            )
        }
}
