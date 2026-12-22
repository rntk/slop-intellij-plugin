package dev.insight.review.wall

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import dev.insight.agent.ChatBackend
import dev.insight.agent.ChatMessage
import dev.insight.agent.ToolCallEvent
import dev.insight.codereview.CODE_WALL_LABELS
import dev.insight.diff.DIFFS_WALL_LABELS
import dev.insight.settings.PreferenceKeys
import kotlinx.coroutines.CoroutineScope
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.KeyStroke

/** Walls save the mode a test switches to in application properties; tests that switch it call this so the next starts in Cards. */
internal fun resetSavedWallModes() {
    listOf(DIFFS_WALL_LABELS, CODE_WALL_LABELS).forEach { PropertiesComponent.getInstance().unsetValue(PreferenceKeys.wallMode(it.id)) }
}

internal fun layoutTree(component: Container) {
    component.doLayout()
    component.components.filterIsInstance<Container>().forEach(::layoutTree)
}

internal fun pressKey(
    surface: JComponent,
    stroke: String,
) = surface
    .getActionForKeyStroke(KeyStroke.getKeyStroke(stroke))!!
    .actionPerformed(ActionEvent(surface, 0, null))

internal fun leftPress(
    target: Component,
    x: Int,
    y: Int,
) = target.dispatchEvent(
    MouseEvent(target, MouseEvent.MOUSE_PRESSED, 0L, InputEvent.BUTTON1_DOWN_MASK, x, y, 1, false, MouseEvent.BUTTON1),
)

internal fun clickSummaryToggle(block: WallView.BlockView) {
    val toggle = block.summaryToggle!!
    leftPress(block, toggle.centerX.toInt(), toggle.centerY.toInt())
}

/** Wall chats whose backend answers every question with nothing. */
internal fun silentWallChats(
    project: Project,
    scope: CoroutineScope,
) = WallChats(project, scope, backend = {
    object : ChatBackend {
        override suspend fun reply(
            messages: List<ChatMessage>,
            onToolCall: suspend (ToolCallEvent) -> Unit,
        ) = ""
    }
}, welcome = { "" })
