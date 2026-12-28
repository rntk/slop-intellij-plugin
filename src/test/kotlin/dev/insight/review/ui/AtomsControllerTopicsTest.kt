package dev.insight.review.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ChatTool
import dev.insight.agent.TraceFile
import dev.insight.codereview.CodeReviewState
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.model.CodeFile
import dev.insight.review.CanvasTabKey
import dev.insight.review.atoms.AtomChatPipeline
import dev.insight.review.atoms.AtomKind
import dev.insight.review.atoms.AtomSummaries
import dev.insight.review.atoms.AtomUnit
import dev.insight.review.atoms.ReviewAtom
import dev.insight.review.atoms.ReviewDialect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicInteger

class AtomsControllerTopicsTest : BasePlatformTestCase() {
    private val file = codeFile("src/A.kt", "fun a() = 1\n")
    private val unit = AtomUnit.of(listOf(ReviewAtom("one", file.path, AtomKind.DECLARATION, "a", 1..1, "fun a() = 1", "")))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val confirmation = CompletableDeferred<Boolean>()
    private val requests = AtomicInteger()
    private val asked = mutableListOf<Int>()
    private var controller: AtomsController<CodeFile>? = null

    private val mode =
        object : AtomsMode<CodeFile> {
            override val chat = AtomChatPipeline(ReviewDialect.CODE, emptyList())

            override suspend fun extract(files: List<CodeFile>): List<ReviewAtom> = emptyList()

            override fun chatTools(): List<ChatTool> = emptyList()

            override fun scopeName() = "src"

            override suspend fun confirmLargeRun(
                requests: Int,
                scopeLabel: String,
                what: String,
            ): Boolean {
                asked += requests
                return confirmation.await()
            }

            override fun traceFiles(files: List<CodeFile>): List<TraceFile> = emptyList()

            override fun openFile(path: String) = Unit
        }

    private fun controller(complete: CompletionFn): AtomsController<CodeFile> {
        val state = CodeReviewState().apply { update(codeSnapshot(file)) }
        state.show(CanvasTabKey.Atoms)
        state.atoms.merge(AtomSummaries(listOf(unit)), mapOf(file.path to file.fingerprint))
        return AtomsController(project, scope, state, mode, complete, { false }, {}, {}, {}, {}).also { controller = it }
    }

    private fun completion(answer: String): CompletionFn =
        {
            requests.incrementAndGet()
            Completion(answer)
        }

    override fun tearDown() {
        try {
            controller?.let(Disposer::dispose)
            scope.cancel()
        } finally {
            super.tearDown()
        }
    }

    private fun AtomsController<CodeFile>.awaitIdle() {
        PlatformTestUtil.waitWithEventsDispatching("Atom topics should finish", { content()?.atomTopicsRunning == false }, 20)
    }

    fun testGeneratingTopicsLabelsEveryAtomGroupAfterConfirmation() {
        val controller = controller(completion("""{"topic":"Core > Input"}"""))
        confirmation.complete(true)

        controller.actions.toggleAtomTopics()
        controller.awaitIdle()

        val content = controller.content()!!
        assertEquals(mapOf(unit.key to "Core > Input"), content.atomTopics)
        assertNull(content.atomTopicsStatus)
        assertFalse(content.canGenerateAtomTopics)
        assertEquals(listOf(1), asked)
        assertEquals(1, requests.get())
    }

    fun testDecliningTheRunAsksTheAssistantNothing() {
        val controller = controller(completion("""{"topic":"Core"}"""))
        confirmation.complete(false)

        controller.actions.toggleAtomTopics()
        controller.awaitIdle()

        assertEquals(emptyMap<String, String>(), controller.content()!!.atomTopics)
        assertEquals(0, requests.get())
    }

    fun testTogglingARunningGenerationStopsIt() {
        val controller = controller(completion("""{"topic":"Core"}"""))

        controller.actions.toggleAtomTopics()
        PlatformTestUtil.waitWithEventsDispatching("The run should ask first", { asked.isNotEmpty() }, 20)
        assertTrue(controller.content()!!.atomTopicsRunning)
        controller.actions.toggleAtomTopics()
        controller.awaitIdle()

        assertEquals("Atom topic generation stopped", controller.content()!!.atomTopicsStatus)
        assertEquals(0, requests.get())
    }

    fun testAGenerationStoppedBeforeItBeganCanRunAgain() {
        val controller = controller(completion("""{"topic":"Core > Input"}"""))
        confirmation.complete(true)

        controller.actions.toggleAtomTopics()
        controller.actions.toggleAtomTopics()
        controller.awaitIdle()

        assertEquals("Atom topic generation stopped", controller.content()!!.atomTopicsStatus)
        assertEquals(emptyList<Int>(), asked)

        controller.actions.toggleAtomTopics()
        controller.awaitIdle()
        assertEquals(mapOf(unit.key to "Core > Input"), controller.content()!!.atomTopics)
    }

    fun testUnusableAnswersReportAnIncompleteRun() {
        val controller = controller(completion("not a topic"))
        confirmation.complete(true)

        controller.actions.toggleAtomTopics()
        controller.awaitIdle()

        val content = controller.content()!!
        assertEquals(emptyMap<String, String>(), content.atomTopics)
        assertTrue(content.atomTopicsStatus, content.atomTopicsStatus!!.startsWith("Atom topic generation incomplete."))
    }
}
