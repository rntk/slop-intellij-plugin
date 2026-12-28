package dev.insight.diff.walk.ui

import dev.insight.diff.ReviewSnapshot
import dev.insight.diff.walk.HunkStatus
import dev.insight.diff.walk.RenameFixture
import dev.insight.diff.walk.RoutedModel
import dev.insight.diff.walk.WalkPhase
import dev.insight.diff.walk.WalkProgress
import dev.insight.diff.walk.WalkScope
import dev.insight.diff.walk.Walkthrough
import dev.insight.diff.walk.WalkthroughWorkflow
import dev.insight.diff.walk.walkHunks
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class WalkthroughRunnerTest {
    /** Stands in for the EDT: the runner's state is only touched on it. */
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + ui)
    private val snapshot = ReviewSnapshot(RenameFixture.files, emptyList())
    private val hunks = walkHunks(RenameFixture.files)
    private val titles = mutableListOf<String>()
    private val saved = mutableListOf<Walkthrough>()
    private var changes = 0
    private var current = true

    private val runner =
        WalkthroughRunner(
            scope,
            ui,
            indicator = { title, work ->
                titles += title
                work { _, _ -> }
            },
            changed = { changes++ },
        )

    @After fun tearDown() {
        scope.cancel()
        ui.close()
    }

    private fun start(
        walkScope: WalkScope? = null,
        completion: suspend () -> CompletionFn = { RoutedModel()::complete },
    ): Job =
        runner.start(
            snapshot,
            hunks,
            focus = null,
            walkScope,
            current = { current },
            completion,
            workflow = { WalkthroughWorkflow(it, null, Prompts.BUNDLED) },
            save = { saved.add(it) },
        )

    /** A model that never answers, after telling that it was asked. */
    private fun stuck(asked: CompletableDeferred<Unit>): suspend () -> CompletionFn =
        {
            {
                asked.complete(Unit)
                awaitCancellation()
            }
        }

    private fun onUi(block: suspend CoroutineScope.() -> Unit) = runBlockingWithTimeout<Unit> { withContext(ui, block) }

    @Test fun `a run saves its walkthrough and clears its status`() =
        onUi {
            val job = start()
            assertSame(job, runner.running)
            assertEquals("Starting…", runner.progress)
            assertEquals("The start is shown at once", 1, changes)
            job.join()
            assertTrue(saved.last().complete)
            assertEquals(listOf("Building diff walkthrough"), titles)
            assertNull(runner.running)
            assertNull(runner.progress)
            assertNull(runner.message)
            assertTrue(changes > saved.size)
        }

    @Test fun `a scoped run is named by its pick and keeps its key`() =
        onUi {
            val pick = WalkScope("Function render", listOf(hunks.first().id))
            start(pick).join()
            assertEquals(pick.key, runner.runKey)
            assertEquals(listOf("Walking through Function render"), titles)
            assertEquals(pick.key, saved.last().scope?.key)
        }

    @Test fun `without a model every hunk is listed as not linked`() =
        onUi {
            start { throw IllegalArgumentException("no key") }.join()
            assertTrue(runner.message!!.startsWith("No assistant is configured (no key)."))
            assertTrue(hunks.all { saved.single().statusOf(it.id) == HunkStatus.UNLINKED })
            assertEquals(emptyList<String>(), titles)
            assertNull(runner.progress)

            runner.clearMessage("another pick")
            assertNotNull(runner.message)
            runner.clearMessage(null)
            assertNull(runner.message)
        }

    @Test fun `a failure is told and ends the run`() =
        onUi {
            start { throw IllegalStateException("broken") }.join()
            assertEquals("The walkthrough failed: broken", runner.message)
            assertNull(runner.running)
            assertNull(runner.progress)
        }

    @Test fun `stopping saves what was found so far, without a message`() =
        onUi {
            val asked = CompletableDeferred<Unit>()
            val job = start(completion = stuck(asked))
            asked.await()
            runner.stop()
            job.join()
            assertFalse(saved.last().complete)
            assertTrue(saved.last().missingHunks().isEmpty())
            assertNull(runner.message)
            assertNull(runner.progress)
        }

    @Test fun `a run stopped before it began clears its status`() =
        onUi {
            val job = start()
            runner.stop()
            job.join()
            assertNull(runner.progress)
            assertNull(runner.message)
            assertNull(runner.running)
            assertEquals("The start and the end are shown", 2, changes)
            assertEquals(emptyList<Walkthrough>(), saved)
            assertEquals(emptyList<String>(), titles)
        }

    @Test fun `a run reset before it began does not touch the next one`() =
        onUi {
            val old = start()
            runner.reset()
            val asked = CompletableDeferred<Unit>()
            val next = start(completion = stuck(asked))
            old.join()
            assertSame(next, runner.running)
            assertNotNull(runner.progress)
        }

    @Test fun `a reset run neither saves nor touches the next one`() =
        onUi {
            val asked = CompletableDeferred<Unit>()
            val old = start(completion = stuck(asked))
            asked.await()
            runner.reset()
            assertNull(runner.progress)
            saved.clear()
            val asked2 = CompletableDeferred<Unit>()
            val next = start(completion = stuck(asked2))
            old.join()
            asked2.await()
            assertSame(next, runner.running)
            assertNotNull(runner.progress)
            assertTrue("Only the next run saves", saved.none { !it.complete && it.warnings.isNotEmpty() })
        }

    @Test fun `a run of a changed diff saves nothing and reports nothing`() =
        onUi {
            val gate = CompletableDeferred<CompletionFn>()
            val job = start { gate.await() }
            current = false
            val before = changes
            gate.complete { Completion("Done.") }
            job.join()
            assertEquals(emptyList<Walkthrough>(), saved)
            assertEquals(before, changes)
        }

    @Test fun `the fraction is known only while walking and at the end`() {
        fun fraction(
            phase: WalkPhase,
            total: Int,
        ) = walkProgressFraction(WalkProgress(phase, 1, total, 0))
        assertEquals(0.25, fraction(WalkPhase.WALKING, 4)!!, 0.0)
        assertNull(fraction(WalkPhase.WALKING, 0))
        assertNull(fraction(WalkPhase.TRIAGE, 4))
        assertNull(fraction(WalkPhase.VERIFYING, 4))
        assertEquals(1.0, fraction(WalkPhase.DONE, 4)!!, 0.0)
    }

    @Test fun `the reply tells how the run ended`() {
        assertEquals("The walkthrough did not run.", walkthroughReply(null, null))
        assertEquals("It failed.", walkthroughReply(null, "It failed."))
        val done = Walkthrough(hunks).ensureEveryHunkShown()
        assertTrue(walkthroughReply(done.copy(complete = true), null).startsWith("Built the walkthrough: "))
        val early = walkthroughReply(done.copy(complete = false, warnings = listOf("Cut short.")), "It failed.")
        assertTrue(early, early.startsWith("It failed.\n\nThe walkthrough stopped early: "))
        assertTrue(early, "\n- Cut short." in early)
    }
}
