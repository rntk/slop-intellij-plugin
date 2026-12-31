package dev.insight.review.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.llm.CompletionFn
import dev.insight.review.safety.SafetyResultCache
import dev.insight.review.safety.SafetyTriageStore
import dev.insight.review.safety.llm.SafetyScanLimits
import dev.insight.review.safety.scanner.ScannerSettings
import dev.insight.review.safety.scanner.isExecutableAvailable
import dev.insight.review.safety.scanner.scannerRunner
import dev.insight.settings.ChatSettings
import dev.insight.settings.PreferenceKeys
import dev.insight.settings.configuredContextChars
import dev.insight.settings.configuredDecisionLimits
import dev.insight.settings.configuredDecisions
import dev.insight.settings.configuredPrompts
import dev.insight.settings.decisionsIdentity
import dev.insight.settings.decisionsSetupProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

/** The configured models, scanners and stores of [project]; [complete] replaces the configured model (tests). */
internal fun projectSafetyPorts(
    project: Project,
    mode: SafetyMode,
    complete: CompletionFn?,
    cache: SafetyResultCache?,
): SafetyPorts =
    SafetyPorts(
        mode = mode,
        model = { if (complete == null) configuredSafetyModel() else SafetyModel("Model", "override") { complete } },
        scanLimits = {
            // A larger window does not raise the limit: a model overlooks more in a long conversation.
            SafetyScanLimits().let { it.copy(contextChars = minOf(it.contextChars, configuredContextChars(it.contextChars))) }
        },
        prompts = ::configuredPrompts,
        decisions = { configuredDecisions() },
        decisionLimits = ::configuredDecisionLimits,
        decisionsIdentity = ::decisionsIdentity,
        decisionsProblem = ::decisionsSetupProblem,
        scannerRunner = scannerRunner(project),
        programFound = ::isExecutableAvailable,
        projectDirectory = project.basePath?.let(Path::of),
        scannerSettings = ScannerSettings.getInstance(),
        triage = project.service<SafetyTriageStore>(),
        cache = cache,
        focusMemory = ProjectSafetyFocus(project),
        withProgress = { title, work -> withBackgroundProgress(project, title, cancellable = true) { work() } },
    )

private fun configuredSafetyModel(): SafetyModel {
    val settings = ChatSettings.getInstance()
    val configuration = settings.selectedConfiguration()
    val createClient = settings.clientSnapshot()
    return SafetyModel(
        settings.state.defaultModel?.label ?: configuration.label,
        with(configuration) { listOf(provider.name, baseUrl, model.trim(), maxOutputTokens).joinToString("\n") },
    ) { withContext(Dispatchers.IO) { createClient()::complete } }
}

private class ProjectSafetyFocus(
    private val project: Project,
) : SafetyFocusMemory {
    override var focus: String
        get() = PropertiesComponent.getInstance(project).getValue(PreferenceKeys.SAFETY_SCAN_FOCUS).orEmpty()
        set(value) = PropertiesComponent.getInstance(project).setValue(PreferenceKeys.SAFETY_SCAN_FOCUS, value, "")
}
