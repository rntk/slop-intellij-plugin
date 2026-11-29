package dev.insight.ui

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil

/** The `notificationGroup` id registered in plugin.xml for transient workbench status. */
internal const val WORKBENCH_NOTIFICATION_GROUP = "Insight Workbench"

/** Shows a non-modal balloon with [text] as plain text; it is escaped because notification content is HTML. */
internal fun notifyWorkbench(project: Project?, title: String, text: String, type: NotificationType = NotificationType.INFORMATION) {
    if (project != null && project.isDisposed) return
    Notification(WORKBENCH_NOTIFICATION_GROUP, title, StringUtil.escapeXmlEntities(text), type).notify(project)
}
