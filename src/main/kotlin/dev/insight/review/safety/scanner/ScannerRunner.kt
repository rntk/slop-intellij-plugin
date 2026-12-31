package dev.insight.review.safety.scanner

import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.model.normalizeLineSeparators
import dev.insight.model.sourceLines
import dev.insight.review.LineSide
import dev.insight.review.patchLines
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.SafetyLocation
import dev.insight.review.safety.SafetyProblem
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/** How one scanner's process went, for the user to see. */
data class ScannerDiagnostics(
    /** The command as run, quoted for reading; it is never given to a shell. */
    val commandLine: String,
    /** Null when the process did not finish. */
    val exitCode: Int?,
    val duration: Duration,
    val stderrTail: String = "",
)

data class ScannerResult(
    val scanner: ScannerConfig,
    val run: SafetyRun,
    /** Null when no process was started. */
    val diagnostics: ScannerDiagnostics? = null,
    /**
     * Why the scanner did not do its job; also the first of [run]'s problems. When set, an empty list of findings does not
     * mean there is nothing to find.
     */
    val failure: String? = null,
)

/**
 * Runs external scanners over the reviewed files, one after another; one that fails does not stop the others. Scanners can
 * run code of the project (a compiler, their config files), so nothing runs unless [isTrusted].
 */
class ScannerRunner(
    private val processes: ProcessRunner,
    private val isTrusted: () -> Boolean,
    private val findExecutable: (String) -> Path?,
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
    private val maxOutputBytes: Int = MAX_OUTPUT_BYTES,
) {
    /**
     * Runs every one of [scanners], enabled or not. [onResult] gets each result as soon as it is known, on a background
     * thread, so a cancelled call still delivers the finished ones. Cancellation kills the running process and deletes the
     * temporary files.
     */
    suspend fun run(
        scanners: List<ScannerConfig>,
        files: List<ReviewSource>,
        projectDirectory: Path?,
        onResult: (ScannerResult) -> Unit = {},
    ): List<ScannerResult> =
        withContext(Dispatchers.IO) {
            if (!isTrusted()) {
                return@withContext scanners.map { failed(it, "Scanners do not run in an untrusted project").also(onResult) }
            }
            val reviewed = files.map(::read)
            scanners.map { scanner ->
                coroutineContext.ensureActive()
                val result =
                    try {
                        scan(scanner, reviewed, projectDirectory)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed(scanner, "${scanner.name} could not run: ${e.message ?: e.javaClass.simpleName}")
                    }
                result.also(onResult)
            }
        }

    /** A reviewed file and the text available for mapping coordinates. [problem] explains why a snapshot is unavailable. */
    private data class Reviewed(
        val source: ReviewSource,
        val text: String?,
        val problem: String?,
    ) {
        val isPatch = source is PatchSource
        val rows by lazy { text?.let(::sourceLines).orEmpty() }

        /** The after-side lines the diff added. */
        val changedLines: Set<Int> by lazy {
            val patch = (source as? PatchSource)?.patch.orEmpty()
            patchLines(normalizeLineSeparators(patch))
                .filter { it.marker == '+' && it.side == LineSide.AFTER }
                .mapTo(HashSet()) { it.number }
        }

        /** Lines next to a removal, which a finding can also be about. */
        val removalPoints: Set<Int> by lazy {
            val patch = (source as? PatchSource)?.patch.orEmpty()
            val rows = patchLines(normalizeLineSeparators(patch))
            val points = HashSet<Int>()
            var next: Int? = null
            for (row in rows.asReversed()) {
                if (row.marker == '-') next?.let(points::add) else next = row.number
            }
            points
        }
    }

    private fun read(source: ReviewSource): Reviewed {
        if (source is ReviewFile && source.status == "deleted") {
            return Reviewed(source, null, "Not scanned: the file was deleted")
        }
        return try {
            val text = if (source is PatchSource) source.after else source.text
            val problem = if (text == null) "Not scanned: no text of the file is available" else null
            Reviewed(source, text?.let(::normalizeLineSeparators), problem)
        } catch (e: IllegalStateException) {
            Reviewed(source, null, "Not scanned: ${e.message ?: "the file could not be read"}")
        }
    }

    private suspend fun scan(
        scanner: ScannerConfig,
        reviewed: List<Reviewed>,
        projectDirectory: Path?,
    ): ScannerResult {
        val executable =
            findExecutable(scanner.executable)
                ?: return failed(scanner, "${scanner.name} was not found: '${scanner.executable}' is not an executable on PATH")
        val work = Files.createTempDirectory(tempRoot, "insight-scan-").toRealPath()
        try {
            val problems = mutableListOf<SafetyProblem>()
            val snapshot = scanner.workspace == ScannerWorkspace.SNAPSHOT
            val root: Path
            val targets: Map<String, Reviewed>
            if (snapshot) {
                root = Files.createDirectory(work.resolve("scan"))
                targets = writeSnapshot(root, reviewed, problems)
            } else {
                val project = projectDirectory ?: return failed(scanner, "${scanner.name} needs a project directory")
                root = project.toRealPath()
                targets = projectTargets(project, reviewed, problems)
            }
            if (targets.isEmpty()) return failed(scanner, "${scanner.name} did not run: there is no file to scan", problems)

            val report = work.resolve("report")
            val command = listOf(executable.toString()) + scanner.arguments.map { substitute(it, root, report) }
            val timeout = scanner.timeoutSeconds.takeIf { it > 0 } ?: ScannerConfig.DEFAULT_TIMEOUT_SECONDS
            val started = TimeSource.Monotonic.markNow()
            val outcome = processes.run(ProcessSpec(command, root, timeout, maxOutputBytes))
            val diagnostics =
                ScannerDiagnostics(
                    command
                        .joinToString(" ", transform = ::quote),
                    outcome.exitCode,
                    started.elapsedNow(),
                    outcome.stderr.takeLast(STDERR_TAIL).trim(),
                )
            return evaluate(scanner, outcome, report, root, targets, problems, diagnostics)
        } finally {
            // Does not follow links the scanner may have made. Not suspending, so it also runs when cancelled.
            deleteTree(work)
        }
    }

    private fun evaluate(
        scanner: ScannerConfig,
        outcome: ProcessOutcome,
        reportFile: Path,
        root: Path,
        targets: Map<String, Reviewed>,
        problems: MutableList<SafetyProblem>,
        diagnostics: ScannerDiagnostics,
    ): ScannerResult {
        val name = scanner.name
        val toFile = scanner.arguments.any { ScannerConfig.OUTPUT in it }
        if (outcome.timedOut) return failed(scanner, "$name timed out after ${scanner.timeoutSeconds} s", problems, diagnostics)
        val exit = outcome.exitCode
        var failure =
            if (exit == 0 || exit in scanner.findingExitCodes) {
                null
            } else {
                "$name failed with exit code $exit"
            }
        if (outcome.stdoutTruncated || outcome.stderrTruncated) {
            val message = "$name wrote more than $maxOutputBytes bytes of output; the rest was dropped"
            if (outcome.stdoutTruncated && !toFile) return failed(scanner, failure ?: message, problems, diagnostics)
            problems += SafetyProblem(message)
        }
        val report =
            try {
                val text = if (toFile) readReport(reportFile) else outcome.stdout
                if (scanner.output == ScannerOutput.SARIF) {
                    if (text.isBlank()) throw ReportFormatException("The report is empty")
                    parseSarif(text)
                } else {
                    parseLines(text)
                }
            } catch (e: ReportFormatException) {
                return failed(scanner, failure ?: "$name gave no usable report. ${e.message}", problems, diagnostics)
            }

        report.problems.forEach { problems += SafetyProblem("$name: ${scrub(it, root, scanner)}") }
        if (failure == null && report.failed && report.issues.isEmpty()) failure = "$name reports that its run did not succeed"
        if (failure == null && report.failed) {
            problems += SafetyProblem("$name reports that its run did not succeed, so it may not have checked everything")
        }
        if (report.suppressed > 0) {
            val what = if (report.suppressed == 1) "1 result is" else "${report.suppressed} results are"
            problems += SafetyProblem("$name: $what marked as suppressed and not listed")
        }
        if (failure == null && exit != 0 && report.issues.isEmpty() && report.suppressed == 0) {
            failure = "$name exited with code $exit but reported no finding; it probably could not check everything"
        }

        val findings = mutableListOf<SafetyFinding>()
        val rowsByPath = HashMap<String, List<String>>()
        var outside = 0
        for (issue in report.issues) {
            val path = issue.path?.let { relativePath(it, root) }
            val target = path?.let(targets::get)
            if (target == null) {
                outside++
                continue
            }
            val rows =
                rowsByPath.getOrPut(path) {
                    // A scanner can modify the project, so verify that the coordinates still use the reviewed text.
                    val matches =
                        scanner.workspace == ScannerWorkspace.SNAPSHOT ||
                            (target.text != null && diskText(root.resolve(path)) == target.text)
                    if (matches) target.rows else emptyList()
                }
            findings += finding(scanner, issue, target, root, rows)
        }
        if (outside > 0) {
            val noun = if (outside == 1) "finding" else "findings"
            problems += SafetyProblem("$name: hid $outside $noun outside the reviewed files")
        }
        failure?.let { problems.add(0, SafetyProblem(it)) }
        return ScannerResult(scanner, SafetyRun(SafetySource.SCANNER, findings.distinct(), problems = problems), diagnostics, failure)
    }

    private fun finding(
        scanner: ScannerConfig,
        issue: ReportedIssue,
        target: Reviewed,
        root: Path,
        rows: List<String>,
    ): SafetyFinding {
        val lines =
            issue.lines
                ?.takeIf { !it.isEmpty() && it.first in 1..rows.size }
                ?.let { it.first..minOf(it.last, rows.size) }
        val excerpt =
            if (lines == null) {
                ""
            } else {
                val length = minOf(lines.last - lines.first + 1, MAX_EXCERPT_LINES)
                rows.subList(lines.first - 1, lines.first - 1 + length).joinToString("\n")
            }
        val changed =
            if (!target.isPatch || lines == null) {
                null
            } else {
                target.changedLines.any { it in lines } || target.removalPoints.any { it in lines }
            }
        return SafetyFinding(
            source = SafetySource.SCANNER,
            origin = scanner.name,
            rule = issue.rule,
            title = scrub(issue.title, root, scanner),
            detail = scrub(issue.detail, root, scanner),
            severity = issue.severity,
            location = SafetyLocation(target.source.path, lines),
            excerpt = excerpt,
            suggestion = issue.suggestion?.let { scrub(it, root, scanner) },
            onChangedLine = changed,
        )
    }

    /** Writes the reviewed texts under [root] and returns them by the relative path written. */
    private fun writeSnapshot(
        root: Path,
        reviewed: List<Reviewed>,
        problems: MutableList<SafetyProblem>,
    ): Map<String, Reviewed> {
        val written = LinkedHashMap<String, Reviewed>()
        for (file in reviewed) {
            val path = file.source.path
            if (file.text == null) {
                problems += SafetyProblem(checkNotNull(file.problem), path)
                continue
            }
            val relative = safeRelativePath(file.source.filePath)
            if (relative == null) {
                problems += SafetyProblem("Not scanned: the path is not a plain relative path", path)
                continue
            }
            try {
                val target = root.resolve(relative).normalize()
                check(target.startsWith(root))
                Files.createDirectories(target.parent)
                Files.writeString(target, file.text, StandardOpenOption.CREATE_NEW)
                written[relative] = file
                if (relative.substringAfterLast('/').lowercase() in SCANNER_CONFIGS) {
                    problems += SafetyProblem("This reviewed file can change what a scanner reports or hide findings", path)
                }
            } catch (e: IOException) {
                problems += SafetyProblem("Not scanned: could not write a copy (${e.javaClass.simpleName})", path)
            } catch (_: InvalidPathException) {
                problems += SafetyProblem("Not scanned: the path is not valid on this system", path)
            }
        }
        // Semgrep skips test directories by default; an empty ignore file makes it scan every reviewed file.
        val ignore = root.resolve(SEMGREP_IGNORE)
        if (written.isNotEmpty() && !Files.exists(ignore)) Files.createFile(ignore)
        return written
    }

    /** The reviewed files that are in the project, by their path relative to it. */
    private fun projectTargets(
        project: Path,
        reviewed: List<Reviewed>,
        problems: MutableList<SafetyProblem>,
    ): Map<String, Reviewed> {
        val targets = LinkedHashMap<String, Reviewed>()
        val bases = listOf(project.toAbsolutePath().normalize(), project.toRealPath())
        for (file in reviewed) {
            val path = file.source.path
            val relative =
                try {
                    val absolute = Path.of(file.source.absolutePath)
                    val base = bases.firstOrNull { absolute.isAbsolute && absolute.normalize().startsWith(it) }
                    base?.relativize(absolute.normalize())?.toString()?.replace('\\', '/')
                } catch (_: InvalidPathException) {
                    null
                } ?: safeRelativePath(file.source.filePath)
            val disk = relative?.let { diskText(bases[1].resolve(it)) }
            if (relative == null || disk == null) {
                problems += SafetyProblem("Not scanned: the file is not in the project directory", path)
                continue
            }
            if (file.text == null) {
                problems += SafetyProblem("The reviewed text is not available; the file on disk was scanned", path)
            } else if (disk != file.text) {
                problems += SafetyProblem("The file on disk differs from the reviewed text. Findings are shown without line numbers", path)
            }
            targets.putIfAbsent(relative, if (disk == file.text) file else file.copy(text = null))
        }
        return targets
    }

    private fun diskText(file: Path): String? =
        try {
            if (Files.isRegularFile(file)) normalizeLineSeparators(Files.readAllBytes(file).decodeToString()) else null
        } catch (_: IOException) {
            null
        }

    private fun readReport(file: Path): String {
        // A link could make us read any file.
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw ReportFormatException("No report file was written")
        }
        if (Files.size(file) > maxOutputBytes) throw ReportFormatException("The report is larger than $maxOutputBytes bytes")
        return Files.readAllBytes(file).decodeToString()
    }

    /** Messages that name the temporary copy are meaningless to the reader. */
    private fun scrub(
        text: String,
        root: Path,
        scanner: ScannerConfig,
    ): String = if (scanner.workspace == ScannerWorkspace.SNAPSHOT) text.replace("$root/", "").replace(root.toString(), ".") else text

    private fun substitute(
        argument: String,
        root: Path,
        report: Path,
    ): String = PLACEHOLDER.replace(argument) { if (it.value == ScannerConfig.DIR) root.toString() else report.toString() }

    private fun failed(
        scanner: ScannerConfig,
        failure: String,
        problems: List<SafetyProblem> = emptyList(),
        diagnostics: ScannerDiagnostics? = null,
    ) = ScannerResult(
        scanner,
        SafetyRun(SafetySource.SCANNER, problems = listOf(SafetyProblem(failure)) + problems),
        diagnostics,
        failure,
    )

    companion object {
        const val MAX_OUTPUT_BYTES = 8 * 1024 * 1024
        private const val STDERR_TAIL = 2000
        private const val MAX_EXCERPT_LINES = 20
        private const val SEMGREP_IGNORE = ".semgrepignore"

        /** Files that scanners read from the scanned directory by themselves. */
        private val SCANNER_CONFIGS =
            setOf(
                ".gitleaks.toml",
                ".gitleaksignore",
                SEMGREP_IGNORE,
                "trivy.yaml",
                ".trivyignore",
                ".trivyignore.yaml",
                ".bandit",
                "osv-scanner.toml",
            )
        private val PLACEHOLDER = Regex("\\{dir}|\\{output}")
    }
}

/** Deletes [root] without following links; a link itself is deleted. Best effort, since a scanner may have locked a file. */
private fun deleteTree(root: Path) {
    if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
        try {
            Files.list(root).use { it.toList() }.forEach(::deleteTree)
        } catch (_: IOException) {
            // What cannot be listed cannot be emptied; the delete below fails too.
        }
    }
    try {
        Files.deleteIfExists(root)
    } catch (_: IOException) {
        // Left for the system's own cleanup of temporary files.
    }
}

/**
 * [path] with `/` separators, or null unless it names a file under the root it is resolved against. `.git` is refused
 * because tools that call Git would obey a config written there.
 */
internal fun safeRelativePath(path: String): String? {
    val normal = path.replace('\\', '/')
    if (normal.isBlank() || '\u0000' in normal || isAbsolutePath(normal)) return null
    val parts = normal.split('/').filter { it.isNotEmpty() && it != "." }
    if (parts.isEmpty() || parts.any { it == ".." || it.equals(".git", ignoreCase = true) }) return null
    return parts.joinToString("/")
}

/** A reported path relative to [root], or null when it is outside. */
private fun relativePath(
    path: String,
    root: Path,
): String? {
    if (!isAbsolutePath(path)) return safeRelativePath(path)
    return try {
        var file = Path.of(path).normalize()
        if (!file.startsWith(root) && Files.exists(file)) file = file.toRealPath()
        if (file.startsWith(root)) safeRelativePath(root.relativize(file).toString()) else null
    } catch (_: IOException) {
        null
    } catch (_: InvalidPathException) {
        null
    }
}

private fun quote(argument: String): String =
    if (argument.isNotEmpty() && argument.all { it.isLetterOrDigit() || it in "-_./=:,+@" }) {
        argument
    } else {
        "'" + argument.replace("'", "'\\''") + "'"
    }
