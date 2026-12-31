package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey.SafetyPage
import dev.insight.review.safety.KeyedFinding
import dev.insight.review.safety.SafetyDismissal
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.llm.SafetyContextRead
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult

/** Where one kind of check stands. */
internal data class SafetyProgress(
    val running: Boolean = false,
    /** What [done] and [total] count, such as "requests". */
    val unit: String = "",
    val done: Int = 0,
    val total: Int = 0,
    /** Why the last run could not start or ended early. */
    val failure: String? = null,
    /** The review changed after the run: its results are of the earlier files. */
    val stale: Boolean = false,
)

/** What a run would cost, for the start button and the confirmation of a large run. */
internal data class SafetyEstimate(
    val requests: Int,
    val files: Int,
)

/**
 * The state all Safety pages of one review share. Pages read it and call the actions; they keep only view state such as a
 * selection or a filter. EDT only. Every action returns at once, and [addListener] tells when something changed.
 */
internal interface SafetySession {
    val project: Project
    val isDiff: Boolean
    val reviewName: String
    val fileCount: Int

    /** Whether the review is loading its files, so no run can start. */
    val refreshing: Boolean

    /** Calls [changed] on the EDT after any change of the state below, until [parent] is disposed. */
    fun addListener(
        parent: Disposable,
        changed: () -> Unit,
    )

    /** Findings of every finished or running check, keyed together so equal ones stay apart. */
    val findings: List<KeyedFinding>
    val dismissals: Map<String, SafetyDismissal>

    /** One entry per kind of check that ran; its problems and coverage say what was not checked. */
    val runs: Map<SafetySource, SafetyRun>

    fun progress(source: SafetySource): SafetyProgress

    /** Stops the run and keeps what it has. */
    fun stop(source: SafetySource)

    fun dismiss(
        keys: Collection<String>,
        reason: String?,
    )

    fun reopen(keys: Collection<String>)

    /** The rows a model was sent of [path], loaded off the EDT; null when the file left the review or cannot be read. */
    suspend fun evidence(path: String): SafetyEvidence?

    /** The reviewed files among [paths], by path. */
    fun files(paths: Set<String>): Map<String, ReviewSource>

    /** The files the Findings page is narrowed to, as another view asked; null for all. */
    val fileScope: SafetyFileScope?

    fun showFiles(scope: SafetyFileScope?)

    /** Opens the file at the finding: the diff in a diff review, else the source. */
    fun open(finding: KeyedFinding)

    /** Opens another Safety page of this review. */
    fun openPage(page: SafetyPage)

    // Scanners

    val scanners: List<ScannerConfig>

    /** Results of the last run by scanner id. */
    val scannerResults: Map<String, ScannerResult>

    /** Whether the scanner's program can be found; null while that is being looked up. */
    fun isInstalled(scanner: ScannerConfig): Boolean?

    fun updateScanners(scanners: List<ScannerConfig>)

    /** Runs [ids], or every enabled scanner when null. */
    fun runScanners(ids: Set<String>? = null)

    // LLM scan

    /** The focus text of the shown results; empty for none. */
    val scanFocus: String
    val contextReads: List<SafetyContextRead>

    /** Scans [paths] again and keeps the results of the others, or scans every file when null. */
    fun runScan(
        focus: String,
        paths: Set<String>? = null,
    )

    suspend fun estimateScan(paths: Set<String>? = null): SafetyEstimate

    // Checks

    /** The questions of the shown scores. */
    val checkQuestions: List<String>

    /** Scores at or above this, 0..1, are [findings]. Changing it asks nothing again. */
    var checkThreshold: Double

    /** Null when the Decisions API is ready to use, else what to set up. */
    val checksUnavailable: String?

    fun runChecks(questions: List<String>)

    suspend fun estimateChecks(questions: List<String>): SafetyEstimate
}
