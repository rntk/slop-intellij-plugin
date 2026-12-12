package dev.insight.chat

import com.google.gson.JsonObject
import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ChatRole
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.conversationHistory
import dev.insight.llm.LlmMessage
import dev.insight.llm.LlmProvider
import dev.insight.settings.ChatModelSelection
import dev.insight.settings.ChatSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

@Suppress("ktlint:standard:function-naming")
class ChatSessionTest : BasePlatformTestCase() {
    fun `test closing the project discards the sidebar conversation`() {
        val directory = FileUtil.createTempDirectory("insight-chat", "project", true)
        val chatProject = PlatformTestUtil.loadAndOpenProject(directory.toPath(), testRootDisposable)
        val session = chatProject.service<ChatService>()
        assertTrue(session.messages.isNotEmpty())

        PlatformTestUtil.forceCloseProjectWithoutSaving(chatProject)

        assertTrue(chatProject.isDisposed)
        assertTrue(session.messages.isEmpty())
    }

    fun `test clear and discard release the injected factory resources`() {
        val scope = CoroutineScope(SupervisorJob())
        val lifecycle = mutableListOf<String>()
        val session =
            ChatSession(
                project,
                scope,
                object : ChatBackendFactory {
                    override fun create(): ChatBackend = error("Lifecycle operations must not create a backend")

                    override fun clear() {
                        lifecycle += "clear"
                    }

                    override fun dispose() {
                        lifecycle += "dispose"
                    }
                },
                onClear = { lifecycle += "onClear" },
            )
        try {
            session.clear()
            session.discard()
            assertEquals(listOf("clear", "onClear", "dispose"), lifecycle)
            assertTrue(session.messages.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    fun `test cancelling progress clears busy state and allows another turn`() {
        val scope = CoroutineScope(SupervisorJob())
        val backendJob = CompletableDeferred<Job>()
        var requests = 0
        var factories = 0
        val session =
            ChatSession(project, scope, backendFactory = {
                factories++
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        if (++requests == 1) {
                            backendJob.complete(currentCoroutineContext().job)
                            awaitCancellation()
                        }
                        return "Second reply"
                    }
                }
            })
        try {
            session.send("First question")
            PlatformTestUtil.waitWithEventsDispatching("Backend should start", { backendJob.isCompleted }, 5)
            // Native progress cancels a child scope, leaving the owning conversation scope alive.
            runBlocking { backendJob.await() }.cancel()
            PlatformTestUtil.waitWithEventsDispatching("Progress cancellation should end the turn", { !session.busy }, 5)
            assertTrue(scope.isActive)
            assertEquals("Stopped.", session.messages.last().text)
            assertTrue(session.messages.none { it.role == ChatRole.ASSISTANT })

            session.send("Second question")
            PlatformTestUtil.waitWithEventsDispatching("The next turn should finish", { !session.busy }, 5)
            assertEquals("Second reply", session.messages.last().text)
            assertEquals("Each turn gets a fresh backend", 2, factories)
        } finally {
            session.discard()
            scope.cancel()
        }
    }

    fun `test stop cancels the backend and leaves one stopped notice`() {
        val scope = CoroutineScope(SupervisorJob())
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val session =
            ChatSession(project, scope, backendFactory = {
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        started.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
            })
        try {
            session.send("Question")
            PlatformTestUtil.waitWithEventsDispatching("Backend should start", { started.isCompleted }, 5)
            session.stop()
            PlatformTestUtil.waitWithEventsDispatching("Stop should finish", { cancelled.isCompleted && !session.busy }, 5)
            assertEquals(1, session.messages.count { it.text == "Stopped." })
            assertTrue(session.messages.none { it.role == ChatRole.ASSISTANT })
        } finally {
            session.discard()
            scope.cancel()
        }
    }

    fun `test discarding a running conversation cancels its backend and forgets its history`() {
        val scope = CoroutineScope(SupervisorJob())
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val session =
            ChatSession(project, scope, backendFactory = {
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        started.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
            })
        try {
            session.send("Private review topic")
            PlatformTestUtil.waitWithEventsDispatching("Backend should start", { started.isCompleted }, 5)
            session.discard()
            assertTrue(session.messages.isEmpty())
            assertFalse(session.busy)
            PlatformTestUtil.waitWithEventsDispatching("Backend should be cancelled", { cancelled.isCompleted }, 5)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertTrue(session.messages.isEmpty())
            session.send("A closed conversation must stay closed")
            assertTrue(session.messages.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    fun `test a turn cancelled by restart that ends late leaves the next turn running`() {
        val scope = CoroutineScope(SupervisorJob())
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val firstEnded = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        var requests = 0
        val session =
            ChatSession(project, scope, backendFactory = {
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        if (++requests == 1) {
                            firstStarted.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                // Cancellation completes asynchronously, after the next turn has started.
                                withContext(NonCancellable) { releaseFirst.await() }
                                firstEnded.complete(Unit)
                            }
                        }
                        secondStarted.complete(Unit)
                        awaitCancellation()
                    }
                }
            })
        try {
            session.send("First question")
            PlatformTestUtil.waitWithEventsDispatching("First turn should start", { firstStarted.isCompleted }, 5)
            session.restart("New focus")
            session.send("Second question")
            PlatformTestUtil.waitWithEventsDispatching("Second turn should start", { secondStarted.isCompleted }, 5)

            releaseFirst.complete(Unit)
            PlatformTestUtil.waitWithEventsDispatching("First turn should end", { firstEnded.isCompleted }, 5)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

            assertTrue("The old turn must not release the new one", session.busy)
            assertEquals(listOf("New focus", "Second question"), session.messages.map { it.text })
            session.send("Overlapping question")
            assertEquals(2, requests)

            session.stop()
            PlatformTestUtil.waitWithEventsDispatching("Stop should end the active turn", { !session.busy }, 5)
        } finally {
            session.discard()
            scope.cancel()
        }
    }

    fun `test discarding a queued turn clears history even when its scope is already cancelled`() {
        val scope = CoroutineScope(SupervisorJob())
        var requested = false
        val session =
            ChatSession(project, scope, backendFactory = {
                requested = true
                error("A discarded turn must never reach its backend")
            })
        try {
            scope.cancel()
            session.send("Close immediately")
            session.discard()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertFalse(requested)
            assertFalse(session.busy)
            assertTrue(session.messages.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    fun `test restored messages follow the welcome and reach the backend`() {
        val scope = CoroutineScope(SupervisorJob())
        val requests = mutableListOf<List<ChatMessage>>()
        val session =
            ChatSession(
                project,
                scope,
                backendFactory = {
                    object : ChatBackend {
                        override suspend fun reply(
                            messages: List<ChatMessage>,
                            onToolCall: suspend (ToolCallEvent) -> Unit,
                        ): String {
                            requests += messages
                            return "Again."
                        }
                    }
                },
                welcome = "Ask about run.",
                restored =
                    listOf(
                        ChatMessage(ChatRole.NOTICE, "Ask about run."),
                        ChatMessage(ChatRole.USER, "Why?"),
                        ChatMessage(ChatRole.ASSISTANT, "Because."),
                        ChatMessage(ChatRole.NOTICE, "Stopped."),
                    ),
            )
        try {
            assertEquals(listOf("Ask about run.", "Why?", "Because.", "Stopped."), session.messages.map { it.text })
            session.send("And?")
            PlatformTestUtil.waitWithEventsDispatching("Reply should arrive", { !session.busy }, 5)
            // The backend gets the whole transcript, notices included; the history builder decides what the model sees.
            assertEquals(listOf("Ask about run.", "Why?", "Because.", "Stopped.", "And?"), requests.single().map { it.text })
        } finally {
            scope.cancel()
        }
    }

    fun `test the next turn's backend receives earlier tool events for the history digest`() {
        val scope = CoroutineScope(SupervisorJob())
        val received = mutableListOf<List<ChatMessage>>()
        val session =
            ChatSession(project, scope, backendFactory = {
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        received += messages
                        if (received.size ==
                            1
                        ) {
                            onToolCall(ToolCallEvent("read_file", JsonObject().apply { addProperty("path", "a.kt") }, "fun a()", false))
                        }
                        return "Reply ${received.size}"
                    }
                }
            })
        try {
            session.send("First")
            PlatformTestUtil.waitWithEventsDispatching("First turn", { !session.busy }, 5)
            session.send("Second")
            PlatformTestUtil.waitWithEventsDispatching("Second turn", { !session.busy }, 5)
            val second = received[1]
            assertEquals(listOf(ChatRole.NOTICE, ChatRole.USER, ChatRole.TOOL, ChatRole.ASSISTANT, ChatRole.USER), second.map { it.role })
            assertEquals("read_file", second[2].toolCall?.name)
            val folded = conversationHistory(second.dropLast(1), historyChars = 500)
            assertEquals(1, folded.foldedTurns)
            assertTrue(folded.digest!!.contains("Read: read_file(a.kt)"))
            assertEquals(
                listOf(LlmMessage.user("First"), LlmMessage.assistant("Reply 1")),
                conversationHistory(second.dropLast(1), 10_000).turns,
            )
        } finally {
            session.discard()
            scope.cancel()
        }
    }

    fun `test switching the model continues the conversation with the other model`() {
        val settings = ChatSettings.getInstance()
        val original = settings.state
        settings.loadState(
            ChatSettings.State().apply {
                modelList =
                    mutableListOf("a" to "Fast", "b" to "Deep")
                        .map { (id, name) ->
                            ChatSettings.ModelState().apply {
                                this.id = id
                                this.name = name
                                provider = LlmProvider.LLAMA_CPP
                            }
                        }.toMutableList()
                defaultModelId = "a"
            },
        )
        val scope = CoroutineScope(SupervisorJob())
        val created = mutableListOf<String?>()
        val replied = mutableListOf<String?>()
        val received = mutableListOf<List<ChatMessage>>()
        val session =
            ChatSession(project, scope, backendFactory = {
                created += ChatModelSelection.current()
                object : ChatBackend {
                    override suspend fun reply(
                        messages: List<ChatMessage>,
                        onToolCall: suspend (ToolCallEvent) -> Unit,
                    ): String {
                        received += messages
                        replied += withContext(Dispatchers.IO) { ChatModelSelection.current() }
                        return "Reply ${received.size}"
                    }
                }
            })
        try {
            assertEquals("Fast", session.backendLabel)
            session.send("First")
            PlatformTestUtil.waitWithEventsDispatching("First turn", { !session.busy }, 5)
            session.modelId = "b"
            assertEquals("Deep", session.backendLabel)
            session.send("Comment on that")
            PlatformTestUtil.waitWithEventsDispatching("Second turn", { !session.busy }, 5)
            assertEquals(listOf("a", "b"), created)
            assertEquals(listOf("a", "b"), replied)
            assertNull(ChatModelSelection.current())
            assertEquals(listOf("Fast", "Deep"), session.messages.filter { it.role == ChatRole.ASSISTANT }.map { it.model })
            assertEquals("[Reply written by another model, Fast]\n\nReply 1", received[1].single { it.role == ChatRole.ASSISTANT }.text)
            // A model removed from settings falls back to the default.
            session.modelId = "gone"
            assertEquals("Fast", session.backendLabel)
        } finally {
            session.discard()
            scope.cancel()
            settings.loadState(original)
        }
    }
}
