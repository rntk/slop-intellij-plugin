package dev.insight.review.ui

import dev.insight.model.ReviewSource
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One scanner's last [result], and the versions of the files it ran over, by path. */
private class ScannerRecord(
    val result: ScannerResult,
    val files: Map<String, String>,
) {
    /** The result without files that changed since, and with a problem for each file the scanner has not seen. */
    fun shownIn(review: List<ReviewSource>): ScannerResult {
        val current = review.associate { it.path to it.fingerprint }

        fun kept(path: String) = path in current && current[path] == files[path]
        val unseen =
            if (result.failure != null) {
                emptyList()
            } else {
                review
                    .filter { files[it.path] != it.fingerprint }
                    .map { SafetyProblem("Not scanned: the file changed or was added after the scan", it.path) }
            }
        val run =
            result.run.copy(
                findings = result.run.findings.filter { kept(it.location.path) },
                problems =
                    result.run.problems.filter { problem ->
                        problem.path.let { it == null || kept(it) }
                    } + unseen,
            )
        return result.copy(run = run)
    }
}

/** What the scanners found: each one's result, and all of them as one run; null before any ran. */
internal class SafetyScannerResults(
    val byId: Map<String, ScannerResult> = emptyMap(),
    val run: SafetyRun? = null,
)

/** The external scanners of one review: runs, results and which programs are installed. EDT only. */
internal class SafetyScannersRunner(
    private val host: SafetyRunnerHost,
) {
    private val ports = host.ports
    private val job = SafetyRunJob(host.scope, ports.withProgress, host.changed)
    private var outcomes: Map<String, ScannerRecord> = emptyMap()

    /** Scanners the last run did not get to. */
    private var unfinished: List<ScannerConfig> = emptyList()
    private var stale = false
    private var active: Active? = null
    private val installed = HashMap<String, Boolean?>()

    val progress: SafetyProgress get() = job.progress.copy(stale = stale)

    /** One run; [add] is called off the EDT, also by a run that is being cancelled. */
    private class Active(
        val scanners: List<ScannerConfig>,
        files: List<ReviewSource>,
    ) {
        private val fingerprints = files.associate { it.path to it.fingerprint }
        private val finished = LinkedHashMap<String, ScannerRecord>()
        var interrupted = false

        @Synchronized
        fun add(result: ScannerResult): Int {
            finished[result.scanner.id] = ScannerRecord(result, fingerprints)
            return finished.size
        }

        @Synchronized
        fun finished(): Map<String, ScannerRecord> = LinkedHashMap(finished)
    }

    fun capture(): () -> SafetyScannerResults {
        val review = host.files()
        val configured = ports.scannerSettings.scanners.associate { it.id to it.asRun() }
        // A result of another command says nothing about the one now set up, which then reads as not run.
        val shown = (outcomes + active?.finished().orEmpty()).filter { (id, outcome) -> configured[id] == outcome.result.scanner.asRun() }
        val stopped = unfinished.takeIf { active == null }.orEmpty().filter { it.id in configured }
        return { combined(shown.mapValues { (_, outcome) -> outcome.shownIn(review) }, stopped) }
    }

    /** Without what does not change its results. */
    private fun ScannerConfig.asRun() = copy(name = "", enabled = false, description = "")

    private fun combined(
        results: Map<String, ScannerResult>,
        stopped: List<ScannerConfig>,
    ): SafetyScannerResults {
        if (results.isEmpty() && stopped.isEmpty()) return SafetyScannerResults()
        val problems =
            stopped.map {
                SafetyProblem("${it.name} did not finish" + if (it.id in results) "; its earlier results are shown" else "")
            } + results.values.flatMap { it.run.problems }
        return SafetyScannerResults(
            results,
            SafetyRun(
                SafetySource.SCANNER,
                results.values.flatMap { it.run.findings },
                problems = problems.distinct(),
                cancelled = stopped.isNotEmpty(),
            ),
        )
    }

    fun start(ids: Set<String>?) {
        if (job.running) return
        val scanners = ports.scannerSettings.scanners.filter { if (ids == null) it.enabled else it.id in ids }
        val files = host.files()
        if (scanners.isEmpty()) return job.refuse("Turn on at least one scanner.")
        if (files.isEmpty()) return job.refuse("There are no files to scan.")
        val run = Active(scanners, files)
        active = run
        unfinished = emptyList()
        job.start(
            "Running safety scanners",
            "scanners",
            work = { onStep ->
                onStep(0, scanners.size)
                ports.scannerRunner.run(scanners, files, ports.projectDirectory) { onStep(run.add(it), scanners.size) }
                null
            },
            finish = { finish(run) },
        )
    }

    private suspend fun finish(run: Active) {
        val finished = run.finished()
        outcomes = outcomes + finished
        unfinished = run.scanners.filter { it.id !in finished }
        // A result of another scanner may still be of the earlier files.
        if (!run.interrupted) stale = isStale()
        active = null
        checkInstalled()
        host.publish()
    }

    private fun isStale(): Boolean {
        val current = host.files().associate { it.path to it.fingerprint }
        return outcomes.values.any { it.files != current }
    }

    fun stop() = job.stop()

    fun reviewChanged() {
        if (outcomes.isNotEmpty() || active != null) stale = true
        active?.interrupted = true
        job.stop(SAFETY_REVIEW_CHANGED)
    }

    fun isInstalled(program: String): Boolean? {
        if (program !in installed) {
            installed[program] = null
            lookUp(program)
        }
        return installed[program]
    }

    /** Looks for the programs again, since the user may have installed one; what is known stays until then. */
    fun checkInstalled() = installed.keys.toList().forEach(::lookUp)

    private fun lookUp(program: String) {
        host.scope.launch {
            val found = withContext(host.background) { ports.programFound(program) }
            if (installed.put(program, found) != found) host.changed()
        }
    }
}
