package dev.insight.review.safety.scanner

/** The report a scanner writes. */
enum class ScannerOutput {
    SARIF,

    /** `path:line[:column]: message` */
    LINES,
}

/** Where a scanner runs. */
enum class ScannerWorkspace {
    /** A temporary directory holding only the reviewed text, so what is scanned is exactly what is reviewed. */
    SNAPSHOT,

    /** The project directory, for tools that need the whole project, such as those that compile it. */
    PROJECT,
}

/**
 * An external command line scanner. [arguments] are passed one by one, never through a shell, and may contain [DIR] (the
 * directory to scan) and [OUTPUT] (a file for the report). Without [OUTPUT] the report is read from stdout.
 */
data class ScannerConfig(
    val id: String,
    val name: String,
    val enabled: Boolean = false,
    /** A program name looked up on PATH, or an absolute path. */
    val executable: String,
    val arguments: List<String> = emptyList(),
    val output: ScannerOutput = ScannerOutput.SARIF,
    val workspace: ScannerWorkspace = ScannerWorkspace.SNAPSHOT,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    /** Exit codes, besides 0, of a successful run that found something. */
    val findingExitCodes: Set<Int> = emptySet(),
    val description: String = "",
) {
    companion object {
        const val DIR = "{dir}"
        const val OUTPUT = "{output}"
        const val DEFAULT_TIMEOUT_SECONDS = 300
    }
}
