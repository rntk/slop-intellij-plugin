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

/** [id] while it names a configured model of [state], else null. */
internal fun configuredModelId(
    state: ChatSettings.State,
    id: String?,
): String? = id?.takeIf { wanted -> state.models.any { it.id == wanted } }

/**
 * The picker's entries for a choice of [selectedId] from [state]: first [followLabel], the null id that follows another
 * choice (by default the default model, which also stands for an id no longer configured), then every model and the
 * settings.
 */
internal fun chatModelChoices(
    state: ChatSettings.State,
    selectedId: String?,
    followLabel: String = "Default (${state.defaultModel?.label ?: "none"})",
): List<ChatModelChoice> {
    val explicit = configuredModelId(state, selectedId)
    return listOf(ChatModelChoice(null, followLabel, explicit == null)) +
        state.models.map { ChatModelChoice(it.id, it.label, it.id == explicit) } +
        ChatModelChoice(null, "Configure models…", false, opensSettings = true)
}

/** What a [ChatModelPicker] shows and switches: a model id, null following a default. EDT. */
internal interface ChatModelTarget {
    val selectedId: String?

    fun select(id: String?)

    /** The link's text, naming the model in effect. */
    val text: String
    val toolTip: String
    val accessibleName: String
    val title: String get() = "Answer With"

    fun choices(state: ChatSettings.State): List<ChatModelChoice> = chatModelChoices(state, selectedId)
}

/** The name of the model that [modelId] picks (null or no longer configured: the default model), for the chat status line. */
internal fun chatBackendLabel(modelId: String?): String =
    ChatSettings
        .getInstance()
        .state
        .model(modelId)
        ?.label ?: "No LLM model configured"

/**
 * The model of [conversation]'s next reply, shown after [prefix], such as "Orchestrator: ". [existing] is the conversation
 * once it has been made; while it is null the picker shows the default model, and only a switch calls [conversation].
 */
internal class ConversationModelTarget(
    private val conversation: () -> ChatSession,
    private val prefix: String = "",
    private val existing: () -> ChatSession? = conversation,
) : ChatModelTarget {
    override val selectedId: String? get() = existing()?.modelId

    override fun select(id: String?) {
        conversation().modelId = id
    }

    private val label: String get() = existing()?.backendLabel ?: chatBackendLabel(null)

    override val text: String get() = prefix + label
    override val toolTip: String
        get() = "Model for the next reply: $label. Switch to continue this conversation with another model."
    override val accessibleName: String get() = "Model: $label"
}

/**
 * A link naming the model of [target], by default the one the shown conversation's next reply uses; clicking it lists the
 * configured models to switch to. A conversation carries over, so another model can continue it or comment on earlier
 * replies. Call [sync] when the session changes; EDT.
 */
internal class ChatModelPicker(
    private val project: Project,
    private val target: ChatModelTarget,
) : ActionLink("") {
    constructor(project: Project, conversation: () -> ChatSession) : this(project, ConversationModelTarget(conversation))

    constructor(project: Project, session: ChatSession) : this(project, { session })

    init {
        setDropDownLinkIcon()
        addActionListener { showChoices() }
        sync()
    }

    fun sync() {
        text = target.text
        toolTipText = target.toolTip
        getAccessibleContext().accessibleName = target.accessibleName
    }

    private fun showChoices() {
        val choices = target.choices(ChatSettings.getInstance().state)
        val step =
            object : BaseListPopupStep<ChatModelChoice>(target.title, choices) {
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
                            target.select(choice.id)
                        }
                        sync()
                    }
            }
        step.defaultOptionIndex = choices.indexOfFirst { it.selected }.coerceAtLeast(0)
        JBPopupFactory.getInstance().createListPopup(step).show(RelativePoint(this, Point(0, height)))
    }
}
