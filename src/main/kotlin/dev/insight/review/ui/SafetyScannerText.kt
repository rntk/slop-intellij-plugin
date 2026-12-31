package dev.insight.review.ui

import dev.insight.review.safety.scanner.BUILT_IN_SCANNERS
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerOutput
import dev.insight.review.safety.scanner.ScannerResult
import dev.insight.review.safety.scanner.ScannerWorkspace

/** How a scanner's last run reads. A failure is its own kind, so it can never look like a run that found nothing. */
internal enum class ScannerOutcome { NOT_RUN, RUNNING, NO_FINDINGS, FINDINGS, INCOMPLETE, FAILED }

internal data class ScannerStatus(
    val outcome: ScannerOutcome,
    val text: String,
)

internal fun scannerStatus(
    result: ScannerResult?,
    running: Boolean,
): ScannerStatus {
    if (running) return ScannerStatus(ScannerOutcome.RUNNING, "Running…")
    if (result == null) return ScannerStatus(ScannerOutcome.NOT_RUN, "Not run")
    result.failure?.let { return ScannerStatus(ScannerOutcome.FAILED, "Failed: $it") }
    val count = result.run.findings.size
    val words = counted(count, "finding")
    return when {
        result.run.cancelled -> ScannerStatus(ScannerOutcome.INCOMPLETE, "Stopped early, $words")
        count > 0 -> ScannerStatus(ScannerOutcome.FINDINGS, words)
        result.run.problems.isNotEmpty() -> ScannerStatus(ScannerOutcome.INCOMPLETE, "$words, not everything checked")
        else -> ScannerStatus(ScannerOutcome.NO_FINDINGS, words)
    }
}

internal fun counted(
    count: Int,
    noun: String,
): String = "$count $noun${if (count == 1) "" else "s"}"

internal fun installedText(installed: Boolean?): String =
    when (installed) {
        null -> "Looking for program…"
        true -> "Installed"
        false -> "Not installed"
    }

/** The command for reading, with the placeholders still in it: their paths exist only during a run. */
internal fun commandPreview(
    executable: String,
    arguments: List<String>,
): String = (listOf(executable) + arguments).joinToString(" ", transform = ::quoted)

private fun quoted(argument: String): String =
    if (argument.isNotEmpty() && argument.all { it.isLetterOrDigit() || it in "-_./=:,+@{}\\" }) {
        argument
    } else {
        "'" + argument.replace("'", "'\\''") + "'"
    }

internal fun builtInScanner(id: String): ScannerConfig? = BUILT_IN_SCANNERS.find { it.id == id }

/** [scanners] with [changed] in place of the one with its id, or added at the end. */
internal fun withScanner(
    scanners: List<ScannerConfig>,
    changed: ScannerConfig,
): List<ScannerConfig> =
    if (scanners.any { it.id == changed.id }) {
        scanners.map { if (it.id == changed.id) changed else it }
    } else {
        scanners + changed
    }

/** A copy under a free name, turned off so that it does not run before the user has changed it. */
internal fun duplicateScanner(
    scanner: ScannerConfig,
    scanners: List<ScannerConfig>,
    id: String,
): ScannerConfig {
    val names = scanners.mapTo(HashSet()) { it.name.lowercase() }
    val name =
        generateSequence(1) { it + 1 }
            .map { if (it == 1) "${scanner.name} (copy)" else "${scanner.name} (copy $it)" }
            .first { it.lowercase() !in names }
    return scanner.copy(id = id, name = name, enabled = false)
}

/** The fields of the scanner dialog as typed. */
internal data class ScannerForm(
    val name: String = "",
    val executable: String = "",
    /** One argument per line. */
    val arguments: String = ScannerConfig.DIR,
    val output: ScannerOutput = ScannerOutput.SARIF,
    val workspace: ScannerWorkspace = ScannerWorkspace.SNAPSHOT,
    val timeoutSeconds: String = ScannerConfig.DEFAULT_TIMEOUT_SECONDS.toString(),
    val findingExitCodes: String = "",
    val description: String = "",
) {
    /** Blank lines are dropped; spaces inside a line belong to its argument. */
    val argumentList: List<String> get() = arguments.lines().filter { it.isNotBlank() }

    private fun exitCodes(): List<Int?> =
        findingExitCodes.split(',', ' ').filter { it.isNotBlank() }.map { code -> code.trim().toIntOrNull()?.takeIf { it in 0..255 } }

    /** The first field that keeps the scanner from being saved, with what to do; null when all is well. */
    fun problem(otherNames: Collection<String>): ScannerProblem? =
        when {
            name.isBlank() -> ScannerProblem(ScannerField.NAME, "Enter a name")
            otherNames.any { it.equals(name.trim(), ignoreCase = true) } ->
                ScannerProblem(ScannerField.NAME, "Another scanner has this name")
            executable.isBlank() -> ScannerProblem(ScannerField.EXECUTABLE, "Enter a program name or choose a file")
            isRelativePath(executable.trim()) ->
                ScannerProblem(ScannerField.EXECUTABLE, "Use a plain program name or a full path, not a relative path")
            timeoutSeconds.trim().toIntOrNull()?.takeIf { it in 1..MAX_TIMEOUT_SECONDS } == null ->
                ScannerProblem(ScannerField.TIMEOUT, "Enter seconds from 1 to $MAX_TIMEOUT_SECONDS")
            exitCodes().any { it == null } ->
                ScannerProblem(ScannerField.EXIT_CODES, "Enter numbers from 0 to 255, separated by commas")
            else -> null
        }

    /** Call only when [problem] is null. */
    fun toConfig(
        id: String,
        enabled: Boolean,
    ) = ScannerConfig(
        id = id,
        name = name.trim(),
        enabled = enabled,
        executable = executable.trim(),
        arguments = argumentList,
        output = output,
        workspace = workspace,
        timeoutSeconds = timeoutSeconds.trim().toInt(),
        findingExitCodes = exitCodes().filterNotNullTo(LinkedHashSet()),
        description = description.trim(),
    )

    companion object {
        const val MAX_TIMEOUT_SECONDS = 86_400

        fun of(scanner: ScannerConfig) =
            ScannerForm(
                scanner.name,
                scanner.executable,
                scanner.arguments.joinToString("\n"),
                scanner.output,
                scanner.workspace,
                scanner.timeoutSeconds.toString(),
                scanner.findingExitCodes.sorted().joinToString(", "),
                scanner.description,
            )
    }
}

internal enum class ScannerField { NAME, EXECUTABLE, TIMEOUT, EXIT_CODES }

internal data class ScannerProblem(
    val field: ScannerField,
    val message: String,
)

/** The runner ignores relative paths, so that a file among the scanned ones can never be what runs. */
private fun isRelativePath(executable: String): Boolean {
    val absolute = executable.startsWith('/') || executable.startsWith('\\') || Regex("^[A-Za-z]:[/\\\\]").containsMatchIn(executable)
    return !absolute && ('/' in executable || '\\' in executable)
}
