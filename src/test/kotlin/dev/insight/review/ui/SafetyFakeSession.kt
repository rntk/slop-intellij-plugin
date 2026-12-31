package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey.SafetyPage
import dev.insight.review.safety.KeyedFinding
import dev.insight.review.safety.SafetyDismissal
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.keyFindings
import dev.insight.review.safety.llm.SafetyContextRead
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult

/**
 * A [SafetySession] in memory. Set the state, then call [fireChanged]. Actions are recorded in [calls]; dismiss, reopen,
 * updateScanners and the threshold also change the state and notify, like the real session.
 */
internal class SafetyFakeSession(
    override val project: Project,
    override val isDiff: Boolean = false,
) : SafetySession {
    override var reviewName = "Demo review"
    override var fileCount = 1
    override var refreshing = false
    override var findings: List<KeyedFinding> = emptyList()
    override val dismissals = linkedMapOf<String, SafetyDismissal>()
    override val runs = linkedMapOf<SafetySource, SafetyRun>()
    val progress = mutableMapOf<SafetySource, SafetyProgress>()
    val evidence = mutableMapOf<String, SafetyEvidence>()
    override var scanners: List<ScannerConfig> = emptyList()
    override val scannerResults = linkedMapOf<String, ScannerResult>()
    val installed = mutableMapOf<String, Boolean?>()
    override var scanFocus = ""
    override var contextReads: List<SafetyContextRead> = emptyList()
    var scanEstimate = SafetyEstimate(3, 1)
    var checksEstimate = SafetyEstimate(5, 1)
    override var checkQuestions: List<String> = emptyList()
    override var checksUnavailable: String? = null
    override var checkThreshold = 0.5
        set(value) {
            field = value
            calls += "threshold $value"
            fireChanged()
        }

    /** What the page asked for, such as `dismiss [a, b] reason`. */
    val calls = mutableListOf<String>()
    private val listeners = mutableListOf<() -> Unit>()

    fun fireChanged() = listeners.toList().forEach { it() }

    fun show(vararg findings: SafetyFinding) {
        this.findings = keyFindings(findings.toList())
        fireChanged()
    }

    override fun addListener(
        parent: Disposable,
        changed: () -> Unit,
    ) {
        listeners += changed
        Disposer.register(parent) { listeners -= changed }
    }

    override fun progress(source: SafetySource) = progress[source] ?: SafetyProgress()

    override fun stop(source: SafetySource) {
        calls += "stop $source"
    }

    override fun dismiss(
        keys: Collection<String>,
        reason: String?,
    ) {
        calls += "dismiss $keys $reason"
        keys.forEach { dismissals[it] = SafetyDismissal(reason, 1) }
        fireChanged()
    }

    override fun reopen(keys: Collection<String>) {
        calls += "reopen $keys"
        dismissals -= keys.toSet()
        fireChanged()
    }

    override suspend fun evidence(path: String) = evidence[path]

    override fun files(paths: Set<String>): Map<String, ReviewSource> = evidence.filterKeys { it in paths }.mapValues { it.value.file }

    override var fileScope: SafetyFileScope? = null
        private set

    override fun showFiles(scope: SafetyFileScope?) {
        fileScope = scope
        fireChanged()
    }

    override fun open(finding: KeyedFinding) {
        calls += "open ${finding.finding.location.label}"
    }

    override fun isInstalled(scanner: ScannerConfig) = installed[scanner.id]

    override fun updateScanners(scanners: List<ScannerConfig>) {
        calls += "updateScanners"
        this.scanners = scanners
        fireChanged()
    }

    override fun runScanners(ids: Set<String>?) {
        calls += "runScanners $ids"
    }

    override fun runScan(
        focus: String,
        paths: Set<String>?,
    ) {
        calls += "runScan '$focus' $paths"
    }

    override fun openPage(page: SafetyPage) {
        calls += "openPage $page"
    }

    override suspend fun estimateScan(paths: Set<String>?) = scanEstimate

    override fun runChecks(questions: List<String>) {
        calls += "runChecks $questions"
    }

    override suspend fun estimateChecks(questions: List<String>) = checksEstimate
}

/** A finding with only what a test cares about. */
internal fun safetyFinding(
    title: String,
    path: String = "src/A.kt",
    line: Int? = 1,
    severity: SafetySeverity = SafetySeverity.HIGH,
    source: SafetySource = SafetySource.SCANNER,
    rule: String = title,
) = SafetyFinding(
    source = source,
    origin = "demo",
    rule = rule,
    title = title,
    detail = "Detail of $title",
    severity = severity,
    location = SafetyLocation(path, line?.let { it..it }),
    excerpt = title,
)
