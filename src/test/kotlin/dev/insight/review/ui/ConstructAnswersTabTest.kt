package dev.insight.review.ui

import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.SEARCH_TOOLS
import dev.insight.agent.projectContextTools
import dev.insight.codereview.codeFile
import dev.insight.llm.Completion
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmToolCall
import dev.insight.review.constructs.ConstructAnalyzer
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructResult
import dev.insight.review.constructs.buildBatchChatCase
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import java.awt.Component
import java.awt.Container
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JButton

@Suppress("ktlint:standard:function-naming")
class ConstructAnswersTabTest : BasePlatformTestCase() {
    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + if (it is Container) descendants(it) else emptyList() }

    fun `test chats tab runs per-case requests links responses and continues thread`() {
        val alphaSource =
            """
            package demo
            fun alpha() {
                try {
                    step()
                } catch (e: Exception) {
                    println(e)
                }
            }
            """.trimIndent() + "\n"
        val betaSource =
            """
            package demo
            fun beta(x: String?) {
                requireNotNull(x)
            }
            """.trimIndent() + "\n"

        myFixture.addFileToProject("src/demo/Alpha.kt", alphaSource)
        myFixture.addFileToProject("src/demo/Beta.kt", betaSource)

        val files =
            listOf(
                codeFile("src/demo/Alpha.kt", alphaSource),
                codeFile("src/demo/Beta.kt", betaSource),
            )
        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(files) }
        assertEquals(2, report.totalRanges)

        val requests = mutableListOf<CompletionRequest>()
        val replacementStarted = CompletableDeferred<Unit>()
        val replacementCancelled = CompletableDeferred<Unit>()
        val page =
            ConstructsPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { request ->
                        synchronized(requests) { requests += request }
                        val system = request.messages.first { it.role == LlmRole.SYSTEM }.content
                        val userCount = request.messages.count { it.role == LlmRole.USER }
                        if (request.messages.last().content == "Another question?") {
                            replacementStarted.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                replacementCancelled.complete(Unit)
                            }
                        }
                        when {
                            userCount > 1 ->
                                Completion(
                                    "Follow-up confirmed for ${request.messages.last().content}.",
                                    model = "FollowModel",
                                )
                            "src/demo/Alpha.kt" in system -> Completion("Swallowed at src/demo/Alpha.kt:L5-L7.", model = "BatchModel")
                            else -> Completion("Guarded at L3.", model = "BatchModel")
                        }
                    }
                },
                chatTools = { emptyList() },
            )

        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ConstructsCard(files, ConstructResult.Ready(report), isDiff = false, revision = 1))
                assertEquals(3, page.mainTabs.tabCount)
                assertEquals(listOf("Browse", "Answers", "Topics"), (0 until 3).map { page.mainTabs.getTitleAt(it) })
                assertEquals(page.chatsTab.component, page.mainTabs.getComponentAt(1))
                assertEquals(page.topicsTab.component, page.mainTabs.getComponentAt(2))
                page.mainTabs.selectedComponent = page.chatsTab.component
                assertTrue(page.isChatsActive())
                assertEquals(0, page.chatsTab.cardCount())
                page.chatsTab.ask("Does this swallow failures?")
            }

            PlatformTestUtil.waitWithEventsDispatching("Batch chat requests should finish", {
                !page.chatsTab.isRunning()
            }, 20)

            val alphaCase = buildBatchChatCase(report.files[0], report.files[0].ranges[0], files[0], isDiff = false)
            val betaCase = buildBatchChatCase(report.files[1], report.files[1].ranges[0], files[1], isDiff = false)

            ApplicationManager.getApplication().invokeAndWait {
                // One separate request per occurrence (never combined into a single mega-request).
                assertEquals(2, requests.size)
                assertEquals(2, page.chatsTab.cardCount())
                assertEquals("Swallowed at src/demo/Alpha.kt:L5-L7.", page.chatsTab.cardAnswerText(alphaCase.id))
                assertEquals("Guarded at L3.", page.chatsTab.cardAnswerText(betaCase.id))

                // Re-asking the exact same question hits cache without new LLM requests.
                page.chatsTab.ask("  Does this swallow   failures? ")
                assertFalse(page.chatsTab.isRunning())
                assertEquals(2, requests.size)
            }

            // Verify Report Viewer link preprocessing resolves clickable file/line links inside cards.
            val panes =
                ApplicationManager.getApplication().invokeAndWait<List<LinkedTextPane>> {
                    descendants(page.chatsTab.component).filterIsInstance<LinkedTextPane>().onEach {
                        addTestPeer(it, testRootDisposable)
                    }
                }
            assertEquals(2, panes.size)
            PlatformTestUtil.waitWithEventsDispatching("Card links should resolve", {
                panes.all { it.renderedLinks.isNotEmpty() }
            }, 15)
            ApplicationManager.getApplication().invokeAndWait {
                val alphaLinks = page.chatsTab.cardLinks(alphaCase.id)
                assertTrue(alphaLinks.any { it.primaryPath == "src/demo/Alpha.kt" && it.lines == 5..7 })
                val betaLinks = page.chatsTab.cardLinks(betaCase.id)
                assertTrue(betaLinks.any { it.primaryPath == "src/demo/Beta.kt" && it.lines == 3..3 })
            }

            // Click/open thread on Alpha to continue chatting about that specific occurrence.
            ApplicationManager.getApplication().invokeAndWait {
                page.chatsTab.openThread(alphaCase.id)
                assertEquals(alphaCase.id, page.chatsTab.shownChatCaseId())
                val panel = page.chatsTab.activeChatPanel()
                assertNotNull(panel)
                panel!!.send("Should we log it instead?")
            }

            PlatformTestUtil.waitWithEventsDispatching("Follow-up chat turn should finish", {
                page.chatsTab.cardFollowUpCount(alphaCase.id) == 1 &&
                    requests.size == 3
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                val followUpRequest = requests.last()
                val userMessages = followUpRequest.messages.filter { it.role == LlmRole.USER }
                val assistantMessages = followUpRequest.messages.filter { it.role == LlmRole.ASSISTANT }
                assertEquals(2, userMessages.size)
                assertEquals("Does this swallow failures?", userMessages[0].content)
                assertEquals("Should we log it instead?", userMessages[1].content)
                assertEquals(1, assistantMessages.size)
                assertTrue(assistantMessages[0].content.contains("Swallowed at src/demo/Alpha.kt:L5-L7."))

                // Filter and group toggles work cleanly, and keep the cards they hide and show again.
                val cardsBefore = page.chatsTab.visibleCases().associate { it.id to page.chatsTab.cardView(it.id) }
                page.chatsTab.filterField.text = "Beta"
                page.chatsTab.flushFilter()
                assertEquals(1, page.chatsTab.cardCount())
                val betaId =
                    page.chatsTab
                        .visibleCases()
                        .single()
                        .id
                assertSame(cardsBefore[betaId], page.chatsTab.cardView(betaId))
                page.chatsTab.filterField.text = ""
                page.chatsTab.flushFilter()
                cardsBefore.forEach { (id, card) -> assertSame(card, page.chatsTab.cardView(id)) }
                assertNotNull(page.chatsTab.cardAnswerText(alphaCase.id))
                page.chatsTab.groupByFileCheckBox.isSelected = false
                page.chatsTab.groupByFileCheckBox.actionListeners.forEach {
                    it.actionPerformed(java.awt.event.ActionEvent(page.chatsTab.groupByFileCheckBox, 0, ""))
                }
                assertEquals(2, page.chatsTab.cardCount())

                // Collapse/expand toggle updates button label and preserves cards.
                page.chatsTab.expandToggleButton.doClick()
                assertEquals("Expand all", page.chatsTab.expandToggleButton.text)
                assertEquals(2, page.chatsTab.cardCount())

                // Export still works while Chats tab is active.
                val (entries, _) = page.currentExport()
                assertEquals(2, entries.size)

                page.chatsTab.ask("Another question?")
                assertNull(page.chatsTab.activeChatPanel())
                assertEquals("Stop", page.chatsTab.askButton.text)
                assertTrue(page.chatsTab.progressBar.isVisible)
            }
            PlatformTestUtil.waitWithEventsDispatching("Replacement should start", { replacementStarted.isCompleted }, 20)
            page.chatsTab.ask("Does this swallow failures?")
            PlatformTestUtil.waitWithEventsDispatching("Replacement should be cancelled", { replacementCancelled.isCompleted }, 20)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals("Get answers", page.chatsTab.askButton.text)
            assertFalse(page.chatsTab.progressBar.isVisible)
            assertEquals("2 of 2 answered · 1 with follow-ups", page.chatsTab.statusLabel.text)
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test failed occurrence can be retried and project-null mode works`() {
        val ktSource =
            """
            package demo
            fun gamma(flag: Boolean) {
                require(flag)
                check(flag)
            }
            """.trimIndent() + "\n"
        val files = listOf(codeFile("src/demo/Gamma.kt", ktSource))
        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(files) }

        val attempt = AtomicInteger(0)
        val releaseSecond = CompletableDeferred<Unit>()
        val page =
            ConstructsPage(
                project = null,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { _ ->
                        when (attempt.incrementAndGet()) {
                            1 -> throw IOException("transient failure")
                            2 -> releaseSecond.await()
                        }
                        Completion("Recovered answer.", model = "M1")
                    }
                },
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ConstructsCard(files, ConstructResult.Ready(report), isDiff = false, revision = 1))
                page.setKindSelection(setOf(ConstructKind.ASSERTION))
                page.mainTabs.selectedComponent = page.chatsTab.component
                page.chatsTab.ask("Explain?")
            }
            PlatformTestUtil.waitWithEventsDispatching("Failure should appear during the batch", {
                page.chatsTab.statusLabel.text
                    .contains("1 failed") &&
                    attempt.get() == 2
            }, 20)
            val disabledRetry =
                descendants(page.chatsTab.component)
                    .filterIsInstance<JButton>()
                    .single { it.name == "construct-answers-card-retry" }
            assertFalse(disabledRetry.isEnabled)
            disabledRetry.doClick()
            releaseSecond.complete(Unit)
            PlatformTestUtil.waitWithEventsDispatching("Initial failing run should finish", {
                !page.chatsTab.isRunning()
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                val retryBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-retry" }
                assertNotNull(retryBtn)
                assertTrue(retryBtn!!.isEnabled)
                retryBtn.doClick()
            }

            PlatformTestUtil.waitWithEventsDispatching("Retry should finish", {
                !page.chatsTab.isRunning() && attempt.get() == 3
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                assertTrue(
                    page.chatsTab.statusLabel.text
                        .contains("answered"),
                )
                val retryBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-retry" }
                assertNull(retryBtn)
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test batch requests load and execute project tools on demand`() {
        val helperSource =
            """
            package demo
            fun helper(): Nothing = error("boom")
            """.trimIndent() + "\n"
        val callerSource =
            """
            package demo
            fun caller() {
                try {
                    helper()
                } catch (e: Exception) {
                    println(e)
                }
            }
            """.trimIndent() + "\n"

        myFixture.addFileToProject("src/demo/Helper.kt", helperSource)
        myFixture.addFileToProject("src/demo/Caller.kt", callerSource)

        val files = listOf(codeFile("src/demo/Caller.kt", callerSource))
        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(files) }
        val callerCase = buildBatchChatCase(report.files[0], report.files[0].ranges[0], files[0], isDiff = false)

        val requests = mutableListOf<CompletionRequest>()
        val page =
            ConstructsPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { request ->
                        synchronized(requests) { requests += request }
                        when {
                            request.tools.none { it.name == "read_file" } ->
                                Completion(
                                    content = "",
                                    toolCalls =
                                        listOf(
                                            LlmToolCall(
                                                id = "search",
                                                name = SEARCH_TOOLS,
                                                arguments = JsonObject().apply { addProperty("query", "read_file") },
                                            ),
                                        ),
                                    finishReason = FinishReason.TOOL_CALLS,
                                )
                            request.messages.none { it.role == LlmRole.TOOL && "error(\"boom\")" in it.content } ->
                                Completion(
                                    content = "",
                                    toolCalls =
                                        listOf(
                                            LlmToolCall(
                                                id = "call-1",
                                                name = "read_file",
                                                arguments = JsonObject().apply { addProperty("path", "src/demo/Helper.kt") },
                                            ),
                                        ),
                                    finishReason = FinishReason.TOOL_CALLS,
                                )
                            else -> Completion("helper() throws via error(\"boom\") in src/demo/Helper.kt:L2.", model = "ToolModel")
                        }
                    }
                },
                chatTools = { projectContextTools(project) },
            )

        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ConstructsCard(files, ConstructResult.Ready(report), isDiff = false, revision = 1))
                page.mainTabs.selectedComponent = page.chatsTab.component
                page.chatsTab.ask("What does helper() throw?")
            }

            PlatformTestUtil.waitWithEventsDispatching("Batch tool-assisted request should finish", {
                !page.chatsTab.isRunning()
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                assertEquals(3, requests.size)
                assertEquals(listOf(SEARCH_TOOLS), requests[0].tools.map { it.name })
                assertEquals(listOf(SEARCH_TOOLS, "read_file"), requests[1].tools.map { it.name })
                assertTrue(requests[2].messages.any { it.role == LlmRole.TOOL && "error(\"boom\")" in it.content })
                assertEquals(
                    "helper() throws via error(\"boom\") in src/demo/Helper.kt:L2.",
                    page.chatsTab.cardAnswerText(callerCase.id),
                )
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    fun `test result card header tabs switch between response and source code`() {
        val longLines = (1..30).joinToString("\n") { idx -> "    val line$idx = $idx" }
        val alphaSource =
            """
            package demo
            fun alpha() {
            $longLines
                try {
                    step()
                } catch (e: Exception) {
                    println(e)
                }
            }
            """.trimIndent() + "\n"

        myFixture.addFileToProject("src/demo/Alpha.kt", alphaSource)
        val files = listOf(codeFile("src/demo/Alpha.kt", alphaSource))
        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(files) }
        assertEquals(1, report.totalRanges)
        val alphaCase = buildBatchChatCase(report.files[0], report.files[0].ranges[0], files[0], isDiff = false)

        val releaseGate = java.util.concurrent.CountDownLatch(1)
        val page =
            ConstructsPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { _ ->
                        releaseGate.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        Completion("Catch logs the exception.", model = "BatchModel")
                    }
                },
                chatTools = { emptyList() },
            )

        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ConstructsCard(files, ConstructResult.Ready(report), isDiff = false, revision = 1))
                page.mainTabs.selectedComponent = page.chatsTab.component
                page.chatsTab.ask("Does this swallow?")
            }

            // While the LLM request is still running, switch the card to Source tab.
            ApplicationManager.getApplication().invokeAndWait {
                assertEquals(ConstructAnswersTab.CardTab.RESPONSE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals(0, page.chatsTab.activeSourceEditorCount())

                val sourceTabBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-tab-source" }
                assertNotNull(sourceTabBtn)
                sourceTabBtn!!.doClick()

                assertEquals(ConstructAnswersTab.CardTab.SOURCE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals(1, page.chatsTab.activeSourceEditorCount())
                val snippetText = page.chatsTab.cardSourceText(alphaCase.id)
                assertNotNull(snippetText)
                assertTrue(snippetText!!.contains("try {"))
                assertTrue(snippetText.contains("println(e)"))
                assertFalse("Snippet should omit distant lines before full-file toggle", snippetText.contains("val line1 = 1"))

                val modeBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-source-mode" }
                assertNotNull(modeBtn)
                modeBtn!!.doClick()
                val fullText = page.chatsTab.cardSourceText(alphaCase.id)
                assertNotNull(fullText)
                assertTrue(fullText!!.contains("val line1 = 1"))
            }

            // Let the LLM request finish while the card stays on the Source tab.
            releaseGate.countDown()
            PlatformTestUtil.waitWithEventsDispatching("Batch request should finish", {
                !page.chatsTab.isRunning()
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                // Card remains on Source tab even after answer arrives.
                assertEquals(ConstructAnswersTab.CardTab.SOURCE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals("Catch logs the exception.", page.chatsTab.cardAnswerText(alphaCase.id))
                assertEquals(1, page.chatsTab.activeSourceEditorCount())

                // Switching back to Response tab shows the answer and releases the source editor.
                val responseTabBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-tab-response" }
                assertNotNull(responseTabBtn)
                responseTabBtn!!.doClick()
                assertEquals(ConstructAnswersTab.CardTab.RESPONSE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals(0, page.chatsTab.activeSourceEditorCount())

                // Collapsing the card then clicking Source expands it and mounts the source viewer.
                page.chatsTab.expandToggleButton.doClick()
                assertEquals("Expand all", page.chatsTab.expandToggleButton.text)
                assertEquals(0, page.chatsTab.activeSourceEditorCount())

                val sourceTabBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-tab-source" }
                sourceTabBtn!!.doClick()
                assertEquals(ConstructAnswersTab.CardTab.SOURCE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals(1, page.chatsTab.activeSourceEditorCount())
            }
        } finally {
            releaseGate.countDown()
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
        assertEquals(0, page.chatsTab.activeSourceEditorCount())
    }

    fun `test reused parked card expands after collapse all filter expand all and clear filter`() {
        val alphaSource =
            """
            package demo
            fun alpha() {
                try {
                    step()
                } catch (e: Exception) {
                    println(e)
                }
            }
            """.trimIndent() + "\n"
        val betaSource =
            """
            package demo
            fun beta(x: String?) {
                requireNotNull(x)
            }
            """.trimIndent() + "\n"

        myFixture.addFileToProject("src/demo/Alpha.kt", alphaSource)
        myFixture.addFileToProject("src/demo/Beta.kt", betaSource)

        val files =
            listOf(
                codeFile("src/demo/Alpha.kt", alphaSource),
                codeFile("src/demo/Beta.kt", betaSource),
            )
        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(files) }
        val alphaCase = buildBatchChatCase(report.files[0], report.files[0].ranges[0], files[0], isDiff = false)
        val page =
            ConstructsPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = {
                    { Completion("Answered.", model = "BatchModel") }
                },
                chatTools = { emptyList() },
            )

        try {
            ApplicationManager.getApplication().invokeAndWait {
                page.show(ConstructsCard(files, ConstructResult.Ready(report), isDiff = false, revision = 1))
                page.mainTabs.selectedComponent = page.chatsTab.component
                page.chatsTab.ask("Does this swallow?")
            }

            PlatformTestUtil.waitWithEventsDispatching("Batch chat requests should finish", {
                !page.chatsTab.isRunning()
            }, 20)

            ApplicationManager.getApplication().invokeAndWait {
                val alphaCard = page.chatsTab.cardView(alphaCase.id)!!
                assertTrue(descendants(alphaCard).any { it is LinkedTextPane })

                page.chatsTab.expandToggleButton.doClick()
                assertEquals("Expand all", page.chatsTab.expandToggleButton.text)
                assertFalse(descendants(alphaCard).any { it is LinkedTextPane })

                page.chatsTab.filterField.text = "Beta"
                page.chatsTab.flushFilter()
                assertEquals(1, page.chatsTab.cardCount())

                page.chatsTab.expandToggleButton.doClick()
                assertEquals("Collapse all", page.chatsTab.expandToggleButton.text)

                page.chatsTab.filterField.text = ""
                page.chatsTab.flushFilter()
                assertEquals(2, page.chatsTab.cardCount())
                val restoredAlpha = page.chatsTab.cardView(alphaCase.id)!!
                assertSame(alphaCard, restoredAlpha)
                assertTrue(
                    "Parked card should expand after Expand all and clearing filter",
                    descendants(restoredAlpha).any { it is LinkedTextPane },
                )
            }
        } finally {
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
    }

    private fun <T> com.intellij.openapi.application.Application.invokeAndWait(block: () -> T): T {
        var result: T? = null
        invokeAndWait(Runnable { result = block() })
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
