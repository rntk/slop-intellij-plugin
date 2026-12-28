package dev.insight.review.ui

import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.agent.ChatBudget
import dev.insight.agent.ChatProfile
import dev.insight.agent.SEARCH_TOOLS
import dev.insight.agent.projectContextTools
import dev.insight.codereview.codeFile
import dev.insight.linkedtext.LinkedTextPane
import dev.insight.llm.Completion
import dev.insight.llm.CompletionFn
import dev.insight.llm.CompletionRequest
import dev.insight.llm.FinishReason
import dev.insight.llm.LlmRole
import dev.insight.llm.LlmToolCall
import dev.insight.review.constructs.ConstructAnalyzer
import dev.insight.review.constructs.ConstructAnswerPrompts
import dev.insight.review.constructs.ConstructKind
import dev.insight.review.constructs.ConstructResult
import dev.insight.review.constructs.buildBatchChatCase
import dev.insight.settings.PromptSettings
import dev.insight.testing.descendants
import dev.insight.testing.runBlockingWithTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.JComboBox

@Suppress("ktlint:standard:function-naming")
class ConstructAnswersTabTest : BasePlatformTestCase() {
    private class AnsweredSites(
        val page: ConstructsPage,
        val alphaCaseId: String,
        val betaCaseId: String,
    )

    /** A page over one swallowing and one guarding site, after asking every one of them "Does this swallow failures?". */
    private fun answeredSites(completion: CompletionFn): AnsweredSites {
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

        val page =
            ConstructsPage(
                project = project,
                onClose = {},
                onOpenInEditor = { _, _ -> },
                completion = { completion },
                chatTools = { emptyList() },
            )
        page.show(ConstructsCard(files, ConstructResult.Ready(report), isDiff = false, revision = 1))
        page.mainTabs.selectedComponent = page.chatsTab.component
        assertEquals(0, page.chatsTab.cardCount())
        page.chatsTab.ask("Does this swallow failures?")
        PlatformTestUtil.waitWithEventsDispatching("Batch answers should finish", { !page.chatsTab.isRunning() }, 20)
        return AnsweredSites(
            page,
            buildBatchChatCase(report.files[0], report.files[0].ranges[0], files[0], isDiff = false).id,
            buildBatchChatCase(report.files[1], report.files[1].ranges[0], files[1], isDiff = false).id,
        )
    }

    private fun batchAnswer(request: CompletionRequest): Completion {
        val system = request.messages.first { it.role == LlmRole.SYSTEM }.content
        return when {
            request.messages.count { it.role == LlmRole.USER } > 1 ->
                Completion("Follow-up confirmed for ${request.messages.last().content}.", model = "FollowModel")
            "src/demo/Alpha.kt" in system -> Completion("Swallowed at src/demo/Alpha.kt:L5-L7.", model = "BatchModel")
            else -> Completion("Guarded at L3.", model = "BatchModel")
        }
    }

    fun `test answers tab sends one request per occurrence, caches the question and links the answers`() {
        val requests = mutableListOf<CompletionRequest>()
        val sites =
            answeredSites { request ->
                synchronized(requests) { requests += request }
                batchAnswer(request)
            }
        val page = sites.page
        try {
            assertEquals(listOf("Browse", "Answers", "Topics"), (0 until page.mainTabs.tabCount).map { page.mainTabs.getTitleAt(it) })
            assertEquals(page.chatsTab.component, page.mainTabs.getComponentAt(1))
            assertEquals(page.topicsTab.component, page.mainTabs.getComponentAt(2))
            assertTrue(page.isChatsActive())

            // One separate request per occurrence (never combined into a single mega-request).
            assertEquals(2, requests.size)
            assertEquals(2, page.chatsTab.cardCount())
            assertEquals("Swallowed at src/demo/Alpha.kt:L5-L7.", page.chatsTab.cardAnswerText(sites.alphaCaseId))
            assertEquals("Guarded at L3.", page.chatsTab.cardAnswerText(sites.betaCaseId))

            // Re-asking the exact same question hits cache without new LLM requests.
            page.chatsTab.ask("  Does this swallow   failures? ")
            assertFalse(page.chatsTab.isRunning())
            assertEquals(2, requests.size)

            // Report Viewer link preprocessing resolves clickable file/line links inside cards.
            val panes = descendants(page.chatsTab.component).filterIsInstance<LinkedTextPane>()
            panes.forEach { addTestPeer(it, testRootDisposable) }
            assertEquals(2, panes.size)
            PlatformTestUtil.waitWithEventsDispatching("Card links should resolve", {
                panes.all { it.renderedLinks.isNotEmpty() }
            }, 15)
            val alphaLinks = page.chatsTab.cardLinks(sites.alphaCaseId)
            assertTrue(alphaLinks.any { it.primaryPath == "src/demo/Alpha.kt" && it.lines == 5..7 })
            val betaLinks = page.chatsTab.cardLinks(sites.betaCaseId)
            assertTrue(betaLinks.any { it.primaryPath == "src/demo/Beta.kt" && it.lines == 3..3 })
        } finally {
            Disposer.dispose(page)
        }
    }

    fun `test a card's thread continues from its batch answer and a new question cancels the running one`() {
        val requests = mutableListOf<CompletionRequest>()
        val replacementStarted = CompletableDeferred<Unit>()
        val replacementCancelled = CompletableDeferred<Unit>()
        val sites =
            answeredSites { request ->
                synchronized(requests) { requests += request }
                if (request.messages.last().content == "Another question?") {
                    replacementStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        replacementCancelled.complete(Unit)
                    }
                }
                batchAnswer(request)
            }
        val page = sites.page
        try {
            page.chatsTab.openThread(sites.alphaCaseId)
            assertEquals(sites.alphaCaseId, page.chatsTab.shownChatCaseId())
            page.chatsTab.activeChatPanel()!!.send("Should we log it instead?")
            PlatformTestUtil.waitWithEventsDispatching("Follow-up chat turn should finish", {
                page.chatsTab.cardFollowUpCount(sites.alphaCaseId) == 1 && requests.size == 3
            }, 20)

            val followUpRequest = requests.last()
            val userMessages = followUpRequest.messages.filter { it.role == LlmRole.USER }
            val assistantMessages = followUpRequest.messages.filter { it.role == LlmRole.ASSISTANT }
            assertEquals(listOf("Does this swallow failures?", "Should we log it instead?"), userMessages.map { it.content })
            assertEquals(1, assistantMessages.size)
            assertTrue(assistantMessages[0].content.contains("Swallowed at src/demo/Alpha.kt:L5-L7."))

            page.chatsTab.ask("Another question?")
            assertNull(page.chatsTab.activeChatPanel())
            assertEquals("Stop", page.chatsTab.askButton.text)
            assertTrue(page.chatsTab.progressBar.isVisible)
            PlatformTestUtil.waitWithEventsDispatching("Replacement should start", { replacementStarted.isCompleted }, 20)
            page.chatsTab.ask("Does this swallow failures?")
            PlatformTestUtil.waitWithEventsDispatching("Replacement should be cancelled", { replacementCancelled.isCompleted }, 20)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals("Get answers", page.chatsTab.askButton.text)
            assertFalse(page.chatsTab.progressBar.isVisible)
            assertEquals("2 of 2 answered · 1 with follow-ups", page.chatsTab.statusLabel.text)
        } finally {
            Disposer.dispose(page)
        }
    }

    fun `test answer cards survive filtering, grouping and collapsing`() {
        val sites = answeredSites { request -> batchAnswer(request) }
        val page = sites.page
        try {
            // Filter and group toggles keep the cards they hide and show again.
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
            assertNotNull(page.chatsTab.cardAnswerText(sites.alphaCaseId))
            page.chatsTab.groupByFileCheckBox.isSelected = false
            page.chatsTab.groupByFileCheckBox.actionListeners.forEach {
                it.actionPerformed(java.awt.event.ActionEvent(page.chatsTab.groupByFileCheckBox, 0, ""))
            }
            assertEquals(2, page.chatsTab.cardCount())

            // Collapse/expand toggle updates button label and preserves cards.
            page.chatsTab.expandToggleButton.doClick()
            assertEquals("Expand all", page.chatsTab.expandToggleButton.text)
            assertEquals(2, page.chatsTab.cardCount())

            // Export still works while the Answers tab is active.
            val (entries, _) = page.currentExport()
            assertEquals(2, entries.size)
        } finally {
            Disposer.dispose(page)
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

    fun `test batch requests can read project files through the page's tools`() {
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
                assertTrue(requests.last().messages.any { it.role == LlmRole.TOOL && "error(\"boom\")" in it.content })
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
                assertEquals(ConstructAnswerCardTab.RESPONSE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals(0, page.chatsTab.activeSourceEditorCount())

                val sourceTabBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-tab-source" }
                assertNotNull(sourceTabBtn)
                sourceTabBtn!!.doClick()

                assertEquals(ConstructAnswerCardTab.SOURCE, page.chatsTab.cardTab(alphaCase.id))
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
                assertEquals(ConstructAnswerCardTab.SOURCE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals("Catch logs the exception.", page.chatsTab.cardAnswerText(alphaCase.id))
                assertEquals(1, page.chatsTab.activeSourceEditorCount())

                // Switching back to Response tab shows the answer and releases the source editor.
                val responseTabBtn =
                    descendants(page.chatsTab.component)
                        .filterIsInstance<JButton>()
                        .firstOrNull { it.name == "construct-answers-card-tab-response" }
                assertNotNull(responseTabBtn)
                responseTabBtn!!.doClick()
                assertEquals(ConstructAnswerCardTab.RESPONSE, page.chatsTab.cardTab(alphaCase.id))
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
                assertEquals(ConstructAnswerCardTab.SOURCE, page.chatsTab.cardTab(alphaCase.id))
                assertEquals(1, page.chatsTab.activeSourceEditorCount())
            }
        } finally {
            releaseGate.countDown()
            ApplicationManager.getApplication().invokeAndWait { Disposer.dispose(page) }
        }
        assertEquals(0, page.chatsTab.activeSourceEditorCount())
    }

    fun `test With chat tracks follow-ups across conversations`() {
        val source = codeFile("Guard.kt", "fun guard(value: String?) { requireNotNull(value) }")
        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(listOf(source)) }
        val file = report.files.single()
        val caseId = buildBatchChatCase(file, file.ranges.single(), source, isDiff = false).id
        val tab =
            ConstructAnswersTab(
                project = project,
                onOpenInEditor = { _, _ -> },
                revealSite = { _, _ -> },
                completion = { { Completion("Answer") } },
                chatTools = { emptyList() },
                batchBudget = { ChatBudget.of(ChatProfile.FOCUSED) },
                batchDefaultModelLabel = { "Test model" },
            )
        try {
            tab.update(report, listOf(source), isDiff = false)
            val question = "Why is the guard needed?"
            tab.ask(question)
            PlatformTestUtil.waitWithEventsDispatching("Batch answer should finish", { !tab.isRunning() }, 20)
            assertEquals("Answer", tab.cardAnswerText(caseId))

            tab.openThread(caseId)
            val panel = checkNotNull(tab.activeChatPanel())
            val components = descendants(panel)
            val buttons = components.filterIsInstance<JButton>().associateBy { it.name }
            val history = components.filterIsInstance<JComboBox<*>>().single()
            tab.stateFilterCombo.selectedItem = ConstructAnswersTab.StateFilter.WITH_CHAT
            assertEquals(0, tab.cardFollowUpCount(caseId))
            assertEquals(0, tab.cardCount())

            panel.send("Can callers pass null?")
            assertEquals(1, tab.cardCount())
            assertEquals(1, tab.cardFollowUpCount(caseId))

            buttons.getValue("construct-answers-new-chat").doClick()
            assertEquals(1, tab.cardFollowUpCount(caseId))
            panel.send(question)
            assertEquals(2, tab.cardFollowUpCount(caseId))

            history.selectedIndex = 0
            assertEquals(2, tab.cardFollowUpCount(caseId))
            buttons.getValue("construct-answers-delete-chat").doClick()
            assertEquals(1, tab.cardCount())
            assertEquals(1, tab.cardFollowUpCount(caseId))
            buttons.getValue("construct-answers-delete-chat").doClick()
            assertEquals(0, tab.cardCount())
            assertEquals(0, tab.cardFollowUpCount(caseId))
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test follow-up threads follow the prompt version of the displayed answer`() {
        val source = codeFile("Guard.kt", "fun guard(value: String?) { requireNotNull(value) }")
        val report = runBlockingWithTimeout { ConstructAnalyzer(project).analyze(listOf(source)) }
        val file = report.files.single()
        val caseId = buildBatchChatCase(file, file.ranges.single(), source, isDiff = false).id
        val question = "Why is the guard needed?"
        val editedRequest = AtomicReference<CompletionRequest>()
        val tab =
            ConstructAnswersTab(
                project = project,
                onOpenInEditor = { _, _ -> },
                revealSite = { _, _ -> },
                completion = {
                    { request ->
                        when (request.messages.last().content) {
                            "Edited: $question" -> Completion("Updated batch answer.")
                            "Explain the updated answer?" -> {
                                editedRequest.set(request)
                                Completion("Updated explanation.")
                            }
                            else -> Completion("Original answer.")
                        }
                    }
                },
                chatTools = { emptyList() },
            )
        val settings = PromptSettings.getInstance()
        val original = settings.customization
        val part = ConstructAnswerPrompts.QUESTION
        val baseline = original.withoutText(part.id)
        try {
            settings.update { baseline }
            tab.update(report, listOf(source), isDiff = false)
            tab.ask(question)
            PlatformTestUtil.waitWithEventsDispatching("Batch answer should finish", { !tab.isRunning() }, 20)
            assertEquals("Original answer.", tab.cardAnswerText(caseId))

            tab.openThread(caseId)
            val originalPanel = checkNotNull(tab.activeChatPanel())
            originalPanel.send("Explain the original answer?")
            assertEquals(1, tab.cardFollowUpCount(caseId))
            tab.stateFilterCombo.selectedItem = ConstructAnswersTab.StateFilter.WITH_CHAT
            assertEquals(1, tab.cardCount())

            settings.update { it.withText(part, "Edited: {{question}}") }
            tab.openThread(caseId)
            assertSame(originalPanel, tab.activeChatPanel())
            assertEquals(1, tab.cardFollowUpCount(caseId))

            tab.ask(question)
            assertNull(tab.activeChatPanel())
            assertEquals(0, tab.cardFollowUpCount(caseId))
            PlatformTestUtil.waitWithEventsDispatching("Updated batch answer should finish", { !tab.isRunning() }, 20)
            assertEquals(0, tab.cardCount())
            tab.stateFilterCombo.selectedItem = ConstructAnswersTab.StateFilter.ALL
            assertEquals("Updated batch answer.", tab.cardAnswerText(caseId))

            tab.openThread(caseId)
            checkNotNull(tab.activeChatPanel()).send("Explain the updated answer?")
            PlatformTestUtil.waitWithEventsDispatching("Follow-up request should start", { editedRequest.get() != null }, 20)
            val seed = editedRequest.get().messages.single { it.role == LlmRole.ASSISTANT }
            assertEquals("Updated batch answer.", seed.content)

            settings.update { baseline }
            tab.ask(question)
            assertFalse(tab.isRunning())
            assertNull(tab.activeChatPanel())
            assertEquals("Original answer.", tab.cardAnswerText(caseId))
            assertEquals(1, tab.cardFollowUpCount(caseId))
        } finally {
            settings.update { original }
            Disposer.dispose(tab)
        }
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
}
