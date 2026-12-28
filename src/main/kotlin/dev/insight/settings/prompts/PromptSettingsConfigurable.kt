package dev.insight.settings.prompts

import com.intellij.openapi.Disposable
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.util.Disposer
import dev.insight.InsightBundle
import dev.insight.prompts.PromptCatalog
import dev.insight.settings.PromptSettings
import javax.swing.JComponent

/** Settings page for the prompts and tools of every registered pipeline. Edits stay in a draft until they are applied. */
internal class PromptSettingsConfigurable internal constructor(
    private val loadCatalog: () -> PromptCatalog,
) : Configurable,
    Configurable.NoScroll {
    constructor() : this(PromptCatalog::load)

    private var disposable: Disposable? = null
    private var model: PromptSettingsModel? = null

    /** The page while it is open. */
    internal var panel: PromptSettingsPanel? = null
        private set

    override fun getDisplayName(): String = InsightBundle.message("configurable.insight.prompts.display.name")

    override fun createComponent(): JComponent {
        disposeUIResources()
        val parent = Disposer.newDisposable("Prompt settings").also { disposable = it }
        val model = PromptSettingsModel(loadCatalog(), PromptSettings.getInstance().customization).also { this.model = it }
        return PromptSettingsPanel(model, parent).also { panel = it }.component
    }

    override fun getPreferredFocusedComponent(): JComponent? = panel?.tree

    override fun isModified(): Boolean = model?.isModified == true

    override fun reset() {
        model?.load(PromptSettings.getInstance().customization)
        panel?.refresh()
    }

    override fun apply() {
        val model = model ?: return
        model.firstInvalidEdit()?.let { invalid ->
            panel?.select(invalid.pipeline)
            throw ConfigurationException(
                InsightBundle.message(
                    "settings.prompts.apply.invalid",
                    invalid.pipeline.fullTitle,
                    invalid.field.title,
                    invalid.problems.joinToString("; ") { it.message },
                ),
            )
        }
        PromptSettings.getInstance().update(model::mergeInto)
        reset()
    }

    override fun disposeUIResources() {
        disposable?.let(Disposer::dispose)
        disposable = null
        model = null
        panel = null
    }
}
