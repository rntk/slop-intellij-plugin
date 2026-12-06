package dev.insight.settings

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.CollectionListModel
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.InsightBundle
import dev.insight.llm.LlmProvider
import dev.insight.ui.labelListCellRenderer
import org.jetbrains.annotations.PropertyKey
import java.awt.BorderLayout
import java.util.UUID
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

/**
 * Edits the configured models: a list to add, copy and remove them, the default model, and the shown model's options.
 * Edits stay in [models] until the settings are applied.
 */
internal class ModelListEditor {
    /** The models as edited, in order. */
    val models = CollectionListModel<ModelDraft>()
    private val list =
        JBList(models).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            visibleRowCount = 5
            emptyText.text = InsightBundle.message("settings.models.empty")
            cellRenderer =
                object : ColoredListCellRenderer<ModelDraft>() {
                    override fun customizeCellRenderer(
                        list: JList<out ModelDraft>,
                        value: ModelDraft?,
                        index: Int,
                        selected: Boolean,
                        focus: Boolean,
                    ) {
                        value ?: return
                        append(value.name.ifBlank { InsightBundle.message("settings.models.unnamed") })
                        if (value.id ==
                            defaultModelId
                        ) {
                            append(InsightBundle.message("settings.models.default.marker"), SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                        }
                        append(
                            "  ${value.provider.displayName} · ${value.model.ifBlank {
                                InsightBundle.message(
                                    "settings.models.server.model",
                                )
                            }}",
                            SimpleTextAttributes.GRAYED_ATTRIBUTES,
                        )
                    }
                }
        }
    private val defaultChoices = CollectionComboBoxModel<ModelDraft>()
    val defaultChoice =
        ComboBox(defaultChoices).apply {
            renderer = labelListCellRenderer { it.name.ifBlank { InsightBundle.message("settings.models.unnamed") } }
        }
    var defaultModelId: String = ""
        private set

    val name = JBTextField()
    val provider = ComboBox(LlmProvider.entries.toTypedArray())
    val serverUrl = JBTextField()
    val model = JBTextField()
    val apiKey = JBPasswordField()
    val contextWindow = JBTextField()
    val maxOutput = JBTextField()
    val timeout = JBTextField()
    val retries = JBTextField()
    val cachePrompt = JBCheckBox(InsightBundle.message("settings.model.cache.prompt")).apply { registerSettingsMnemonic() }
    val serviceTier = ComboBox<String>()
    val promptCacheKey = JBTextField()
    private val modelComment = comment("")
    private val apiKeyComment = comment("")
    private val cacheComment = comment(InsightBundle.message("settings.model.cache.prompt.comment"))
    private val serviceTierLabel = settingsMnemonicLabel(InsightBundle.message("settings.model.service.tier"), serviceTier)
    private val promptCacheKeyLabel = settingsMnemonicLabel(InsightBundle.message("settings.model.prompt.cache.key"), promptCacheKey)
    private val promptCacheKeyComment = comment(InsightBundle.message("settings.model.prompt.cache.key.comment"))

    /** True while fields are filled from a model, so their listeners don't write it back. */
    private var loading = false

    private val editor: JPanel =
        FormBuilder
            .createFormBuilder()
            .addMnemonicField("settings.model.name", name)
            .addComponentToRightColumn(comment(InsightBundle.message("settings.model.name.comment")))
            .addMnemonicField("settings.model.provider", provider)
            .addMnemonicField("settings.server.url", serverUrl)
            .addComponentToRightColumn(comment(InsightBundle.message("settings.model.project.context.comment")))
            .addMnemonicField("settings.model.model", model)
            .addComponentToRightColumn(modelComment)
            .addMnemonicField("settings.api.key", apiKey)
            .addComponentToRightColumn(apiKeyComment)
            .addMnemonicField("settings.context.window", contextWindow)
            .addComponentToRightColumn(comment(InsightBundle.message("settings.model.context.window.comment")))
            .addMnemonicField("settings.model.max.output", maxOutput)
            .addComponentToRightColumn(comment(InsightBundle.message("settings.model.max.output.comment")))
            .addMnemonicField("settings.model.timeout", timeout)
            .addMnemonicField("settings.model.retries", retries)
            .addComponent(cachePrompt)
            .addComponentToRightColumn(cacheComment)
            .addLabeledComponent(serviceTierLabel, serviceTier)
            .addLabeledComponent(promptCacheKeyLabel, promptCacheKey)
            .addComponentToRightColumn(promptCacheKeyComment)
            .panel

    private fun FormBuilder.addMnemonicField(
        @PropertyKey(resourceBundle = "messages.InsightBundle") key: String,
        field: JComponent,
    ): FormBuilder = addLabeledComponent(settingsMnemonicLabel(InsightBundle.message(key), field), field)

    /** The list with its toolbar above the shown model's options. */
    val component: JComponent =
        JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            val decorated =
                ToolbarDecorator
                    .createDecorator(list)
                    .setAddAction { button ->
                        JBPopupFactory
                            .getInstance()
                            .createPopupChooserBuilder(LlmProvider.entries)
                            .setTitle(InsightBundle.message("settings.models.add.title"))
                            .setItemChosenCallback { add(it) }
                            .createPopup()
                            .show(button.preferredPopupPoint)
                    }.setAddActionName(InsightBundle.message("settings.models.add"))
                    .setRemoveAction { remove() }
                    .setRemoveActionName(InsightBundle.message("settings.models.remove"))
                    .setRemoveActionUpdater { models.size > 1 && list.selectedIndex >= 0 }
                    .addExtraAction(
                        object : DumbAwareAction(
                            InsightBundle.message("settings.models.copy"),
                            InsightBundle.message("settings.models.copy.description"),
                            AllIcons.Actions.Copy,
                        ) {
                            override fun actionPerformed(e: AnActionEvent) = duplicate()

                            override fun update(e: AnActionEvent) {
                                e.presentation.isEnabled = list.selectedIndex >= 0
                            }

                            override fun getActionUpdateThread() = ActionUpdateThread.EDT
                        },
                    ).disableUpDownActions()
                    .createPanel()
            add(decorated, BorderLayout.NORTH)
            add(editor, BorderLayout.CENTER)
        }

    init {
        list.addListSelectionListener { if (!it.valueIsAdjusting) show() }
        defaultChoice.addActionListener {
            if (!loading) {
                (defaultChoice.selectedItem as? ModelDraft)?.let {
                    defaultModelId = it.id
                    list.repaint()
                }
            }
        }
        for (field in listOf<JTextComponent>(name, serverUrl, model, apiKey, contextWindow, maxOutput, timeout, retries, promptCacheKey)) {
            field.document.addDocumentListener(
                object : DocumentListener {
                    override fun insertUpdate(e: DocumentEvent) = edited()

                    override fun removeUpdate(e: DocumentEvent) = edited()

                    override fun changedUpdate(e: DocumentEvent) = edited()
                },
            )
        }
        provider.addActionListener {
            if (!loading) {
                edited()
                showProviderOptions()
            }
        }
        cachePrompt.addActionListener { edited() }
        serviceTier.addActionListener { edited() }
    }

    /** Shows [drafts] with [defaultId] as the default, selecting the model with [selectedId], else the default model. */
    fun reset(
        drafts: List<ModelDraft>,
        defaultId: String,
        selectedId: String? = null,
    ) {
        models.replaceAll(drafts)
        defaultModelId = drafts.firstOrNull { it.id == defaultId }?.id ?: drafts.firstOrNull()?.id.orEmpty()
        refreshDefaultChoices()
        list.selectedIndex = drafts.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 }
            ?: drafts.indexOfFirst { it.id == defaultModelId }.coerceAtLeast(0)
        show()
    }

    val selectedId: String? get() = models.items.getOrNull(list.selectedIndex)?.id

    fun select(index: Int) {
        list.selectedIndex = index
    }

    /** Adds a model of [provider] with its default options, and shows it. */
    fun add(provider: LlmProvider) {
        val taken = models.items.map { it.name.trim().lowercase() }.toSet()
        val name =
            generateSequence(1) { it + 1 }
                .map { if (it == 1) provider.displayName else "${provider.displayName} $it" }
                .first { it.lowercase() !in taken }
        append(ModelDraft(id = newModelId(), name = name, provider = provider))
    }

    /** Adds a copy of the shown model under a new name and its own credential entry. */
    fun duplicate() {
        val source = models.items.getOrNull(list.selectedIndex) ?: return
        val taken = models.items.map { it.name.trim().lowercase() }.toSet()
        val name =
            generateSequence(1) { it + 1 }
                .map { if (it == 1) "${source.name} copy" else "${source.name} copy $it" }
                .first { it.lowercase() !in taken }
        append(source.copy(id = newModelId(), name = name, credential = ""))
    }

    /** Removes the shown model, unless it is the last one; the default passes to the first model left. */
    fun remove() {
        val index = list.selectedIndex
        if (index < 0 || models.size <= 1) return
        val removed = models.getElementAt(index)
        models.remove(index)
        if (removed.id == defaultModelId) defaultModelId = models.getElementAt(0).id
        refreshDefaultChoices()
        list.selectedIndex = index.coerceAtMost(models.size - 1)
        show()
    }

    fun setDefault(id: String) {
        defaultModelId = id
        refreshDefaultChoices()
        list.repaint()
    }

    private fun append(draft: ModelDraft) {
        models.add(draft)
        refreshDefaultChoices()
        list.selectedIndex = models.size - 1
        show()
        name.requestFocusInWindow()
    }

    /** Fills the fields from the selected model. */
    private fun show() {
        val draft = models.items.getOrNull(list.selectedIndex)
        loading = true
        try {
            UIUtil.setEnabled(editor, draft != null, true)
            val shown = draft ?: ModelDraft(id = "", name = "")
            name.text = shown.name
            provider.selectedItem = shown.provider
            serverUrl.text = shown.serverUrl
            model.text = shown.model
            apiKey.text = shown.apiKey
            contextWindow.text = shown.contextWindowTokens
            maxOutput.text = shown.maxOutputTokens
            timeout.text = shown.requestTimeoutSeconds
            retries.text = shown.maxRetries
            cachePrompt.isSelected = shown.cachePrompt
            promptCacheKey.text = shown.promptCacheKey
            showProviderOptions()
            serviceTier.selectedItem = shown.serviceTier
        } finally {
            loading = false
        }
    }

    /** Writes the fields to the selected model. */
    private fun edited() {
        if (loading) return
        val index = list.selectedIndex.takeIf { it >= 0 } ?: return
        val current = models.getElementAt(index)
        val next =
            current.copy(
                name = name.text,
                provider = provider.selectedItem as? LlmProvider ?: current.provider,
                serverUrl = serverUrl.text,
                model = model.text,
                apiKey = String(apiKey.password),
                contextWindowTokens = contextWindow.text,
                maxOutputTokens = maxOutput.text,
                requestTimeoutSeconds = timeout.text,
                maxRetries = retries.text,
                cachePrompt = cachePrompt.isSelected,
                serviceTier = serviceTier.selectedItem as? String ?: "",
                promptCacheKey = promptCacheKey.text,
            )
        if (next == current) return
        models.setElementAt(next, index)
        if (next.name != current.name) refreshDefaultChoices()
    }

    private fun showProviderOptions() {
        val chosen = provider.selectedItem as? LlmProvider ?: LlmProvider.LLAMA_CPP
        val wasLoading = loading
        loading = true
        try {
            serverUrl.emptyText.text = chosen.defaultBaseUrl
            modelComment.text =
                if (chosen == LlmProvider.LLAMA_CPP) {
                    InsightBundle.message("settings.model.model.comment.local")
                } else {
                    InsightBundle.message("settings.model.model.comment")
                }
            apiKeyComment.text =
                InsightBundle.message(
                    if (chosen ==
                        LlmProvider.LLAMA_CPP
                    ) {
                        "settings.model.api.key.comment.optional"
                    } else {
                        "settings.model.api.key.comment.required"
                    },
                )
            cachePrompt.isVisible = chosen == LlmProvider.LLAMA_CPP || chosen == LlmProvider.ANTHROPIC
            cacheComment.isVisible = chosen == LlmProvider.ANTHROPIC
            val tiers =
                when (chosen) {
                    LlmProvider.OPENAI -> listOf("", "auto", "default", "flex", "priority")
                    LlmProvider.ANTHROPIC -> listOf("", "auto", "standard_only")
                    else -> emptyList()
                }
            val tier = serviceTier.selectedItem
            serviceTier.removeAllItems()
            tiers.forEach(serviceTier::addItem)
            serviceTier.selectedItem = tier.takeIf { it in tiers } ?: ""
            serviceTierLabel.isVisible = tiers.isNotEmpty()
            serviceTier.isVisible = tiers.isNotEmpty()
            val openAi = chosen == LlmProvider.OPENAI
            promptCacheKeyLabel.isVisible = openAi
            promptCacheKey.isVisible = openAi
            promptCacheKeyComment.isVisible = openAi
        } finally {
            loading = wasLoading
        }
        if (!loading) edited()
        editor.revalidate()
        editor.repaint()
    }

    private fun refreshDefaultChoices() {
        val wasLoading = loading
        loading = true
        try {
            defaultChoices.replaceAll(models.items)
            defaultChoice.selectedItem = models.items.firstOrNull { it.id == defaultModelId }
        } finally {
            loading = wasLoading
        }
        list.repaint()
    }

    private fun comment(text: String) =
        JBLabel(text).apply {
            componentStyle = UIUtil.ComponentStyle.SMALL
            fontColor = UIUtil.FontColor.BRIGHTER
            setCopyable(false)
            setAllowAutoWrapping(true)
        }

    companion object {
        fun newModelId(): String = UUID.randomUUID().toString()
    }
}
