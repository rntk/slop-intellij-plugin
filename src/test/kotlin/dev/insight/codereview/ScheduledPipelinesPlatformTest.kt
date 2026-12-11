package dev.insight.codereview

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.FileEditorManagerTestCase
import com.intellij.testFramework.PlatformTestUtil
import dev.insight.agent.ChatRole
import dev.insight.review.ReviewPipeline
import java.util.concurrent.CopyOnWriteArrayList

@Suppress("ktlint:standard:function-naming")
class ScheduledPipelinesPlatformTest : FileEditorManagerTestCase() {
    fun `test opening views generates nothing`() {
        val tab = CodeReviewTab(project, null, { emptyList() }, { _, _ -> }, complete = { error("no model") })
        try {
            tab.update(codeSnapshot(codeFile("open/a.kt", "fun a() = 1\n")))
            tab.openSummaries()
            tab.openTopics()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertFalse(tab.workBusy)
            assertTrue(tab.session.messages.none { it.role == ChatRole.USER })
        } finally {
            Disposer.dispose(tab)
        }
    }

    fun `test scheduled pipelines run one after another outside the chat and a failed one is not retried`() {
        val shown = CopyOnWriteArrayList<String>()
        project.messageBus.connect(testRootDisposable).subscribe(
            Notifications.TOPIC,
            object : Notifications {
                override fun notify(notification: Notification) {
                    shown += notification.title
                }
            },
        )
        val tab = CodeReviewTab(project, null, { emptyList() }, { _, _ -> }, complete = { error("no model") })
        try {
            tab.update(codeSnapshot(codeFile("scheduled/a.kt", "fun a() = 1\n"), codeFile("scheduled/b.kt", "fun b() = 2\n")))
            tab.schedule(ReviewPipeline.code)
            PlatformTestUtil.waitWithEventsDispatching(
                "The scheduled pipelines should finish",
                { tab.scheduledPipelines.isEmpty() && !tab.workBusy },
                20,
            )
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            // Each failed run reports once; topic summaries are skipped because the failing model assigned no topics.
            assertEquals(listOf("Summaries incomplete", "Topics incomplete"), shown.filter { it.endsWith("incomplete") })
            assertTrue(tab.session.messages.none { it.role == ChatRole.USER })
        } finally {
            Disposer.dispose(tab)
        }
    }
}
