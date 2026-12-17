package dev.insight.review.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.codeFile
import dev.insight.llm.Completion
import dev.insight.review.constructs.ConstructAnalyzer
import dev.insight.review.constructs.buildBatchChatCase
import dev.insight.testing.runBlockingWithTimeout
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JComboBox

@Suppress("ktlint:standard:function-naming")
class ConstructAnswersFollowUpTest : BasePlatformTestCase() {
    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + if (it is Container) descendants(it) else emptyList() }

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
}
