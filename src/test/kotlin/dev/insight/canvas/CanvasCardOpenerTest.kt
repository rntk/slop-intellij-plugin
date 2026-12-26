package dev.insight.canvas

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.graph.RelationKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** The opener against a real session and a stage that only records what it is asked to show. */
class CanvasCardOpenerTest : BasePlatformTestCase() {
    private class Stage : CanvasCardStage {
        val shown = mutableListOf<String>()
        val statuses = mutableListOf<String>()
        val mounted = hashSetOf(CANVAS_ROOT)
        override var closed = false
        override var revealed: String? = null

        override fun mounted(cardId: String) = cardId in mounted

        override suspend fun ensureLoaded(cardId: String): Boolean {
            if (mounted.add(cardId)) shown += "load $cardId"
            return true
        }

        override fun layOut() = Unit

        override fun reveal(
            cardId: String,
            glide: Boolean,
        ) {
            revealed = cardId
            shown += if (glide) "glide $cardId" else "reveal $cardId"
        }

        override fun revealLine(
            cardId: String,
            line: Int,
        ) {
            shown += "line $cardId:$line"
        }

        override fun scrollSource(
            cardId: String,
            line: Int,
        ) {
            shown += "scroll $cardId:$line"
        }

        override fun status(text: String) {
            statuses += text
        }
    }

    private val stage = Stage()
    private val scope = CoroutineScope(SupervisorJob())
    private lateinit var controller: CanvasSessionController
    private lateinit var opener: CanvasCardOpener
    private val model get() = controller.model

    override fun setUp() {
        super.setUp()
        val file = myFixture.configureByText("Api.java", "class Api {\n    void run() { work(); }\n    void work() {}\n}\n")
        val opened = canvasSessionFile(project, file)
        controller =
            CanvasSessionController(project, file.virtualFile, opened.exploration, opened.root, CanvasSessionModel(opened.session))
        Disposer.register(testRootDisposable, controller)
        runInCanvasBackground { controller.loadRoot() }
        opener = CanvasCardOpener(scope, controller, stage)
    }

    override fun tearDown() {
        try {
            scope.cancel()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testASymbolOpensOnceAndIsShownAgainAfterwards() {
        val (link, target) = controller.link(controller.root!!, "work")
        await(opener.openSymbol(CANVAS_ROOT, link, target))
        val card = model.cards.last()
        assertEquals(CardKind.SYMBOL, card.kind)
        assertEquals(listOf("load ${card.id}", "glide ${card.id}"), stage.shown)
        assertEquals("", stage.statuses.last())

        await(opener.openSymbol(CANVAS_ROOT, link, target))
        assertEquals(2, model.cards.size)
        assertEquals("glide ${card.id}", stage.shown.last())

        await(opener.openSymbol(CANVAS_ROOT, link, Int.MAX_VALUE))
        assertEquals("Could not open symbol: Unknown symbol #${Int.MAX_VALUE}.", stage.statuses.last())
    }

    fun testUsageFilesOpenPastOneThatIsMissing() {
        val client = myFixture.addFileToProject("Client.java", "class Client {\n    void go() { new Api().work(); }\n}\n").virtualFile
        val other = myFixture.addFileToProject("Other.java", "class Other {\n\n    void go() { new Api().work(); }\n}\n").virtualFile

        fun usages(
            path: String,
            name: String,
            line: Int,
        ) = CanvasUsageFile(path, name, listOf(CanvasUsage(0, "go", "go()", path, name, 0, line, RelationKind.CALL)))
        await(
            opener.openUsageFiles(
                CANVAS_ROOT,
                0..2,
                listOf(
                    usages("/missing/Gone.java", "Gone.java", 1),
                    usages(client.path, "Client.java", 2),
                    usages(other.path, "Other.java", 3),
                ),
                "work",
            ),
        )

        val (first, second) = model.cards.drop(1)
        assertEquals(listOf(1), first.usages!!.sites.map { it.line })
        assertEquals("work", second.usages!!.targetName)
        assertEquals(
            listOf("load ${first.id}", "load ${second.id}", "scroll ${second.id}:2", "glide ${first.id}", "line ${first.id}:1"),
            stage.shown,
        )
        assertEquals("Could not open Gone.java: Cannot find Gone.java.", stage.statuses.last())
    }

    fun testATextLinkGoesToTheCardShowingItsLineAndElseOpensOne() {
        val notes = myFixture.addFileToProject("notes.txt", "First\nSecond\n").virtualFile
        val navigator = opener.textNavigator(CANVAS_ROOT)
        navigator.openFile("Api.java", null, 2..2, null)
        waitFor { stage.shown.isNotEmpty() }
        assertEquals(listOf("reveal $CANVAS_ROOT", "line $CANVAS_ROOT:1"), stage.shown)
        assertEquals(1, model.cards.size)

        stage.shown.clear()
        navigator.openFile("notes.txt", notes.path, 2..2, null)
        waitFor { stage.shown.size == 3 }
        val card = model.cards.last()
        assertEquals(CardKind.ATTACHMENT, card.kind)
        assertEquals(listOf("load ${card.id}", "reveal ${card.id}", "line ${card.id}:1"), stage.shown)

        navigator.openFile("absent.txt", null, null, null)
        assertEquals("Cannot find absent.txt.", stage.statuses.last())
    }

    fun testNothingIsShownOnAClosedCanvas() {
        val card = controller.openSelection(CANVAS_ROOT, 0, 5)!!
        stage.closed = true
        opener.show(card.id)
        waitFor { stage.shown.isNotEmpty() }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(listOf("load ${card.id}"), stage.shown)
    }

    private fun await(job: Job) = waitFor { job.isCompleted }

    private fun waitFor(done: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("The opener should finish", done, 30)
}
