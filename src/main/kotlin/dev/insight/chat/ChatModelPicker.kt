package dev.insight.chat

import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListSeparator
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import dev.insight.settings.ChatSettings
import dev.insight.settings.ChatSettingsConfigurable
import java.awt.Point

/** One entry of the model picker: a configured model, the default model ([id] null), or the settings. */
internal data class ChatModelChoice(
    val id: String?,
    val label: String,
    val selected: Boolean,
    val opensSettings: Boolean = false,
)

/** The picker's entries for a conversation that uses [selectedId] (null follows the default), from [state]. */
internal fun chatModelChoices(
    state: ChatSettings.State,
    selectedId: String?,
): List<ChatModelChoice> {
    val models = state.models
    val explicit = selectedId?.takeIf { id -> models.any { it.id == id } }
    return listOf(ChatModelChoice(null, "Default (${state.defaultModel?.label ?: "none"})", explicit == null)) +
        models.map { ChatModelChoice(it.id, it.label, it.id == explicit) } +
        ChatModelChoice(null, "Configure models…", false, opensSettings = true)
}

/**
 * A link naming the model the shown [conversation]'s next reply uses; clicking it lists the configured models to switch to. The conversation
 * carries over, so another model can continue it or comment on earlier replies. Call [sync] when the session changes; EDT.
 */
internal class ChatModelPicker(
    private val project: Project,
    private val conversation: () -> ChatSession,
) : ActionLink("") {
    constructor(project: Project, session: ChatSession) : this(project, { session })

    init {
        setDropDownLinkIcon()
        addActionListener { showChoices() }
        sync()
    }

    fun sync() {
        val label = conversation().backendLabel
        text = label
        toolTipText = "Model for the next reply: $label. Switch to continue this conversation with another model."
        getAccessibleContext().accessibleName = "Model: $label"
    }

    private fun showChoices() {
        val choices = chatModelChoices(ChatSettings.getInstance().state, conversation().modelId)
        val step =
            object : BaseListPopupStep<ChatModelChoice>("Answer With", choices) {
                override fun getTextFor(value: ChatModelChoice) = (if (value.selected) "✓ " else "    ") + value.label

                override fun isSelectable(value: ChatModelChoice) = true

                override fun getSeparatorAbove(value: ChatModelChoice) = if (value.opensSettings) ListSeparator() else null

                override fun onChosen(
                    choice: ChatModelChoice,
                    finalChoice: Boolean,
                ): PopupStep<*>? =
                    doFinalStep {
                        if (choice.opensSettings) {
                            ShowSettingsUtil.getInstance().showSettingsDialog(project, ChatSettingsConfigurable::class.java)
                        } else {
                            conversation().modelId = choice.id
                        }
                        sync()
                    }
            }
        step.defaultOptionIndex = choices.indexOfFirst { it.selected }.coerceAtLeast(0)
        JBPopupFactory.getInstance().createListPopup(step).show(RelativePoint(this, Point(0, height)))
    }
}
