package dev.insight.ui

import com.intellij.notification.NotificationType
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkbenchNotificationsTest {
    @Test fun `createWorkbenchNotification escapes XML entities in title and text and preserves group and type`() {
        val notification =
            createWorkbenchNotification(
                title = "Canvas session: <foo&bar>.kt",
                text = "Error <tag> & \"quotes\"",
                type = NotificationType.WARNING,
                groupId = CANVAS_SESSION_NOTIFICATION_GROUP,
            )

        assertEquals(CANVAS_SESSION_NOTIFICATION_GROUP, notification.groupId)
        assertEquals(NotificationType.WARNING, notification.type)
        assertEquals("Canvas session: &lt;foo&amp;bar&gt;.kt", notification.title)
        assertEquals("Error &lt;tag&gt; &amp; &quot;quotes&quot;", notification.content)
    }

    @Test fun `createWorkbenchNotification defaults to workbench group and information type`() {
        val notification = createWorkbenchNotification(title = "Ready", text = "All good")

        assertEquals(WORKBENCH_NOTIFICATION_GROUP, notification.groupId)
        assertEquals(NotificationType.INFORMATION, notification.type)
    }
}
