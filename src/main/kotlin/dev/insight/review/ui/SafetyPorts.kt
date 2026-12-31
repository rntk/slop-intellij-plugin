package dev.insight.review.ui

import dev.insight.agent.ChatTool
import dev.insight.decisions.DecisionFn
import dev.insight.decisions.DecisionLimits
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyResultCache
import dev.insight.review.safety.SafetyTriageStore
import dev.insight.review.safety.llm.SafetyScanLimits
import dev.insight.review.safety.scanner.ScannerRunner
import dev.insight.review.safety.scanner.ScannerSettings
import java.nio.file.Path

/** What a review supplies to its [SafetySessionImpl]. */
internal interface SafetyMode {
    /** Called on the EDT. */
    fun reviewName(): String

    /** Read-only tools over the reviewed files and the project, for the scan to follow callers. Called on the EDT. */
    fun tools(): List<ChatTool>

    /** Asks before a run of many requests; false cancels it. */
    suspend fun confirmLargeRun(
        requests: Int,
        what: String,
    ): Boolean

    /** Opens the reviewed file at the finding. Called on the EDT. */
    fun open(finding: SafetyFinding)
}

/**
 * The model a scan would use, as set up at one moment: its [label] for the reader, and what tells its results from those of
 * another. [completion] always answers with this model, even if the settings change before it is called.
 */
internal class SafetyModel(
    val label: String,
    val identity: String,
    /** Throws [IllegalStateException] or [IllegalArgumentException] when the model is not usable. */
    val completion: suspend () -> CompletionFn,
)

/** Everything a session reaches outside its review, so that tests can run it with fakes. */
internal class SafetyPorts(
    val mode: SafetyMode,
    val model: () -> SafetyModel,
    val scanLimits: () -> SafetyScanLimits,
    val prompts: () -> Prompts,
    /** Null when the Decisions API is not set up. */
    val decisions: suspend () -> DecisionFn?,
    val decisionLimits: () -> DecisionLimits,
    /** Changes with the Decisions server or model, whose answers must not be mixed. */
    val decisionsIdentity: () -> String,
    /** What is missing before the Decisions API can be used; null when it is ready. */
    val decisionsProblem: suspend () -> String?,
    val scannerRunner: ScannerRunner,
    /** Whether a program can be found; does disk I/O. */
    val programFound: (String) -> Boolean,
    val projectDirectory: Path?,
    val scannerSettings: ScannerSettings,
    val triage: SafetyTriageStore,
    val cache: SafetyResultCache?,
    val focusMemory: SafetyFocusMemory,
    /** Shows IDE progress titled with its first argument around the second, which the user may cancel there. */
    val withProgress: suspend (String, suspend () -> Unit) -> Unit,
)

/** Remembers the focus of the last scan, whose saved results are shown again next time. EDT only. */
internal interface SafetyFocusMemory {
    var focus: String
}
