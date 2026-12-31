package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.insight.model.ReviewSource
import dev.insight.review.CanvasTabKey.SafetyPage
import dev.insight.review.ReviewState
import dev.insight.review.safety.KeyedFinding
import dev.insight.review.safety.SafetyDismissal
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.keyFindings
import dev.insight.review.safety.llm.SafetyContextRead
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val DEFAULT_CHECK_THRESHOLD = 0.7

/** What the pages read, computed together off the EDT so that findings, coverage and problems always match. */
private class ShownSafety(
    val findings: List<KeyedFinding> = emptyList(),
    val runs: Map<SafetySource, SafetyRun> = emptyMap(),
    val scannerResults: Map<String, ScannerResult> = emptyMap(),
    val scanFocus: String = "",
    val contextReads: List<SafetyContextRead> = emptyList(),
    val checkQuestions: List<String> = emptyList(),
    val filesNotFullyChecked: Int = 0,
)

/**
 * The Safety state of one review. Each kind of check has its own runner, which keeps what it found per file; this class
 * shows them together and follows the revisions of [state]. Runs on a single thread, the EDT, to which [scope] must
 * dispatch; cancelling [scope] ends everything.
 */
internal class SafetySessionImpl(
    override val project: Project,
    private val scope: CoroutineScope,
    private val state: ReviewState<*>,
    override val isDiff: Boolean,
    private val ports: SafetyPorts,
    private val background: CoroutineDispatcher = Dispatchers.Default,
    /** The shortest time between two updates of the pages during a run. */
    private val updateMillis: Long = 300,
    /** How often to look whether the user has set up the Decisions API while it is missing. */
    private val setupCheckMillis: Long = 3_000,
    private val showPage: (SafetyPage) -> Unit = {},
) : SafetySession {
    private val host: SafetyRunnerHost =
        SafetyRunnerHost(scope, ports, background, isDiff, { state.snapshotFiles }, ::changed, ::publish)
    private val scan = SafetyScanRunner(host)
    private val checks = SafetyChecksRunner(host)
    private val scannerRuns = SafetyScannersRunner(host)
    private val checkFindings = SafetyCheckFindings()
    private val listeners = mutableListOf<() -> Unit>()
    private var shown = ShownSafety()

    private var revision = state.revision
    private var wasRefreshing = state.refreshing
    private var versions = versions()

    override val reviewName: String get() = ports.mode.reviewName()
    override val fileCount: Int get() = state.snapshotFiles.size
    override val refreshing: Boolean get() = state.refreshing

    override fun addListener(
        parent: Disposable,
        changed: () -> Unit,
    ) {
        listeners += changed
        Disposer.register(parent) { listeners -= changed }
    }

    private fun notifyListeners() {
        if (scope.isActive) listeners.toList().forEach { it() }
    }

    // Updates

    private var updates: Job? = null
    private var updateWanted = false
    private val publishing = Mutex()

    /** Updates the pages soon: at once when nothing was shown lately, else after [updateMillis]. */
    private fun changed() {
        updateWanted = true
        if (updates?.isActive == true) return
        updates =
            scope.launch {
                while (updateWanted) {
                    publish()
                    delay(updateMillis)
                }
            }
    }

    private suspend fun publish(): Unit =
        publishing.withLock {
            updateWanted = false
            val review = state.snapshotFiles
            val scanned = scan.capture()
            val checked = checks.capture()
            val scannerResults = scannerRuns.capture()
            val threshold = checkThreshold
            shown = withContext(background) { shownSafety(review, scanned(), checked(), scannerResults(), threshold) }
            notifyListeners()
        }

    private fun shownSafety(
        review: List<ReviewSource>,
        scanned: SafetyResults?,
        checked: SafetyResults?,
        scanners: SafetyScannerResults,
        threshold: Double,
    ): ShownSafety {
        val checkRun =
            checked?.run(review)?.let { run ->
                val (findings, problems) = checkFindings.of(run.scores, review, threshold)
                run.copy(findings = findings, problems = run.problems + problems)
            }
        val runs = listOfNotNull(scanners.run, scanned?.run(review), checkRun).associateBy { it.source }
        return ShownSafety(
            keyFindings(runs.values.flatMap { it.findings }),
            runs,
            scanners.byId,
            scanned?.focus.orEmpty(),
            scanned?.reads.orEmpty(),
            checked?.questions.orEmpty(),
            filesNotFullyChecked(review, runs.values, scanners.byId.values),
        )
    }

    /** The review moved to other files or started or ended loading them; cheap when neither happened. */
    fun reviewChanged() {
        if (!scope.isActive) return
        val moved = state.revision != revision
        if (!moved && state.refreshing == wasRefreshing) return
        revision = state.revision
        wasRefreshing = state.refreshing
        val next = if (moved) versions() else versions
        if (next != versions) {
            versions = next
            scan.reviewChanged()
            checks.reviewChanged()
            scannerRuns.reviewChanged()
            scope.launch { publish() }
        } else {
            notifyListeners()
        }
        if (pageShown && !state.refreshing) scan.restore()
    }

    private fun versions(): Map<String, String> = state.snapshotFiles.associate { it.path to it.fingerprint }

    private var pageShown = false

    /** A Safety page was opened or selected: restores saved results the first time, and looks at the setup again. */
    fun pageShown() {
        if (!scope.isActive) return
        pageShown = true
        if (!state.refreshing) scan.restore()
        scannerRuns.checkInstalled()
        checkSetup()
        // The model or prompts may be others now, which the shown results then have to say.
        if (shown.runs.isNotEmpty()) changed()
        val stored = ports.triage.dismissals()
        if (stored != dismissals) {
            dismissals = stored
            notifyListeners()
        }
    }

    /** The open findings, and the files not fully checked once something ran. */
    fun stats(): List<ReviewTileStat> {
        if (shown.runs.isEmpty()) return emptyList()
        val open = shown.findings.count { it.key !in dismissals }
        val unchecked = shown.filesNotFullyChecked
        return listOfNotNull(
            countStat(open, "open finding"),
            if (unchecked > 0) countStat(unchecked, "file not fully checked", "files not fully checked") else null,
        )
    }

    // All checks

    override val findings: List<KeyedFinding> get() = shown.findings
    override var dismissals: Map<String, SafetyDismissal> = ports.triage.dismissals()
        private set
    override val runs: Map<SafetySource, SafetyRun> get() = shown.runs

    override fun progress(source: SafetySource): SafetyProgress =
        when (source) {
            SafetySource.SCANNER -> scannerRuns.progress
            SafetySource.LLM -> scan.progress
            SafetySource.CHECK -> checks.progress
        }

    override fun stop(source: SafetySource) =
        when (source) {
            SafetySource.SCANNER -> scannerRuns.stop()
            SafetySource.LLM -> scan.stop()
            SafetySource.CHECK -> checks.stop()
        }

    override fun dismiss(
        keys: Collection<String>,
        reason: String?,
    ) {
        ports.triage.dismiss(keys, reason)
        triageChanged()
    }

    override fun reopen(keys: Collection<String>) {
        ports.triage.reopen(keys)
        triageChanged()
    }

    private fun triageChanged() {
        dismissals = ports.triage.dismissals()
        notifyListeners()
    }

    override suspend fun evidence(path: String): SafetyEvidence? {
        val file = state.snapshotFiles.firstOrNull { it.path == path } ?: return null
        return withContext(background) {
            try {
                SafetyEvidence.of(file)
            } catch (e: CancellationException) {
                throw e // Also an IllegalStateException.
            } catch (_: IllegalStateException) {
                null
            }
        }
    }

    override fun files(paths: Set<String>): Map<String, ReviewSource> =
        state.snapshotFiles.filter { it.path in paths }.associateBy { it.path }

    override var fileScope: SafetyFileScope? = null
        private set

    override fun showFiles(scope: SafetyFileScope?) {
        if (scope == fileScope) return
        fileScope = scope
        notifyListeners()
    }

    override fun open(finding: KeyedFinding) = ports.mode.open(finding.finding)

    override fun openPage(page: SafetyPage) = showPage(page)

    // Scanners

    override val scanners: List<ScannerConfig> get() = ports.scannerSettings.scanners
    override val scannerResults: Map<String, ScannerResult> get() = shown.scannerResults

    override fun isInstalled(scanner: ScannerConfig): Boolean? = scannerRuns.isInstalled(scanner.executable)

    override fun updateScanners(scanners: List<ScannerConfig>) {
        ports.scannerSettings.update(scanners)
        notifyListeners()
        changed()
    }

    override fun runScanners(ids: Set<String>?) = unlessRefreshing { scannerRuns.start(ids) }

    // LLM scan

    override val scanFocus: String get() = shown.scanFocus
    override val contextReads: List<SafetyContextRead> get() = shown.contextReads

    override fun runScan(
        focus: String,
        paths: Set<String>?,
    ) = unlessRefreshing { scan.start(focus, paths) }

    /**
     * Scans [paths] with the focus of the shown results, or else of the last scan, so that the results of the other files stay
     * or are restored. Call it before a page is opened: opening one restores saved results, which a run then would drop.
     */
    fun scanFiles(paths: Set<String>) = runScan(if (SafetySource.LLM in runs) scanFocus else ports.focusMemory.focus, paths)

    override suspend fun estimateScan(paths: Set<String>?): SafetyEstimate = scan.estimate(paths)

    // Checks

    override val checkQuestions: List<String> get() = shown.checkQuestions

    override var checkThreshold: Double = DEFAULT_CHECK_THRESHOLD
        set(value) {
            val bounded = value.coerceIn(0.0, 1.0)
            if (bounded == field) return
            field = bounded
            changed()
        }

    override var checksUnavailable: String? = null
        private set
    private var setupCheck: Job? = null

    /** Settings have no change event, so while something is missing this looks again until it is there. */
    private fun checkSetup() {
        if (setupCheck?.isActive == true) return
        setupCheck =
            scope.launch {
                while (true) {
                    val problem = ports.decisionsProblem()?.let(SafetyChecksRunner::setupText)
                    if (problem != checksUnavailable) {
                        checksUnavailable = problem
                        notifyListeners()
                    }
                    if (problem == null || state.pages.visibleSafetyPages.isEmpty()) break
                    delay(setupCheckMillis)
                }
            }
    }

    override fun runChecks(questions: List<String>) = unlessRefreshing { checks.start(questions) }

    override suspend fun estimateChecks(questions: List<String>): SafetyEstimate = checks.estimate(questions)

    /** Pages disable their buttons while the review loads; a call that comes anyway would run on files about to go. */
    private fun unlessRefreshing(start: () -> Unit) {
        if (scope.isActive && !state.refreshing) start()
    }
}

/** How many files of [review] some check that ran did not read completely, or had a problem with. */
internal fun filesNotFullyChecked(
    review: List<ReviewSource>,
    runs: Collection<SafetyRun>,
    scanners: Collection<ScannerResult>,
): Int {
    if (runs.isEmpty()) return 0
    // A scanner reports no coverage, so when one failed or did not finish, no file is known to be scanned by it.
    val scannerRun = runs.find { it.source == SafetySource.SCANNER }
    if (scannerRun != null && (scannerRun.cancelled || scanners.isEmpty() || scanners.any { it.failure != null })) return review.size
    val incomplete = hashSetOf<String>()
    for (run in runs) {
        run.problems.mapNotNullTo(incomplete) { it.path }
        if (run.source == SafetySource.SCANNER) continue
        val complete = run.coverage.filter { it.complete }.mapTo(hashSetOf()) { it.path }
        review.mapNotNullTo(incomplete) { file -> file.path.takeIf { it !in complete } }
    }
    return review.count { it.path in incomplete }
}
