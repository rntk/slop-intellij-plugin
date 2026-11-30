package dev.insight.ui

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil

/** The `notificationGroup` id registered in plugin.xml for transient workbench status. */
internal const val WORKBENCH_NOTIFICATION_GROUP = "Insight Workbench"

/** The `notificationGroup` id registered in plugin.xml for canvas session notices. */
internal const val CANVAS_SESSION_NOTIFICATION_GROUP = "Insight Canvas Session"

/** The `notificationGroup` id registered in plugin.xml for review summary notices. */
internal const val REVIEW_SUMMARIES_NOTIFICATION_GROUP = "Insight Review Summaries"

/** Builds a non-modal balloon with [title] and [text] escaped as plain text because notification content is HTML. */
internal fun createWorkbenchNotification(
    title: String,
    text: String,
    type: NotificationType = NotificationType.INFORMATION,
    groupId: String = WORKBENCH_NOTIFICATION_GROUP,
): Notification = Notification(groupId, StringUtil.escapeXmlEntities(title), StringUtil.escapeXmlEntities(text), type)

/** Shows a non-modal balloon with [title] and [text] as plain text; both are escaped because notification content is HTML. */
internal fun notifyWorkbench(
    project: Project?,
    title: String,
    text: String,
    type: NotificationType = NotificationType.INFORMATION,
    groupId: String = WORKBENCH_NOTIFICATION_GROUP,
    configure: Notification.() -> Unit = {},
) {
    if (project != null && project.isDisposed) return
    createWorkbenchNotification(title, text, type, groupId).apply(configure).notify(project)
}
