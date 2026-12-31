package dev.insight.review.safety.scanner

import dev.insight.review.safety.scanner.ScannerConfig.Companion.DIR
import dev.insight.review.safety.scanner.ScannerConfig.Companion.OUTPUT

/**
 * The built-in scanners, all off until the user turns one on. Where a tool lets us choose the exit code for findings, it
 * is one the tool does not use for errors.
 */
val BUILT_IN_SCANNERS: List<ScannerConfig> =
    listOf(
        ScannerConfig(
            id = "semgrep",
            name = "Semgrep",
            executable = "semgrep",
            arguments =
                listOf(
                    "scan",
                    "--config",
                    "p/default",
                    "--metrics=off",
                    "--disable-version-check",
                    "--error",
                    "--sarif",
                    "--output",
                    OUTPUT,
                    DIR,
                ),
            findingExitCodes = setOf(1),
            description =
                "Finds insecure code patterns in many languages with the p/default ruleset. Uses the network to download " +
                    "the rules; metrics are off.",
        ),
        ScannerConfig(
            id = "gitleaks",
            name = "Gitleaks",
            executable = "gitleaks",
            arguments =
                listOf("dir", "--report-format", "sarif", "--report-path", OUTPUT, "--exit-code", "10", "--redact", "--no-banner", DIR),
            findingExitCodes = setOf(10),
            description = "Finds passwords, keys and tokens. Works offline.",
        ),
        ScannerConfig(
            id = "trivy",
            name = "Trivy",
            executable = "trivy",
            arguments =
                listOf(
                    "fs",
                    "--scanners",
                    "vuln,secret,misconfig",
                    "--format",
                    "sarif",
                    "--output",
                    OUTPUT,
                    "--exit-code",
                    "10",
                    "--disable-telemetry",
                    "--skip-version-check",
                    DIR,
                ),
            timeoutSeconds = 600,
            findingExitCodes = setOf(10),
            description =
                "Finds vulnerable dependencies, secrets and configuration mistakes. Uses the network to download its " +
                    "databases. Dependencies are checked only when their manifest or lock file is reviewed.",
        ),
        ScannerConfig(
            id = "gosec",
            name = "Gosec",
            executable = "gosec",
            arguments = listOf("-fmt", "sarif", "-out", OUTPUT, "$DIR/..."),
            workspace = ScannerWorkspace.PROJECT,
            timeoutSeconds = 600,
            findingExitCodes = setOf(1),
            description =
                "Finds security problems in Go code. Runs in the project because it compiles the packages; Go may use the " +
                    "network to download modules. Code that does not compile may be skipped.",
        ),
        ScannerConfig(
            id = "bandit",
            name = "Bandit",
            executable = "bandit",
            arguments = listOf("-r", DIR, "-f", "sarif", "-o", OUTPUT),
            findingExitCodes = setOf(1),
            description =
                "Finds security problems in Python code. Works offline. SARIF needs the extra package: " +
                    "pip install \"bandit[sarif]\".",
        ),
        ScannerConfig(
            id = "osv-scanner",
            name = "OSV-Scanner",
            executable = "osv-scanner",
            arguments = listOf("scan", "source", "--format", "sarif", "--output-file", OUTPUT, "-r", DIR),
            findingExitCodes = setOf(1),
            description =
                "Finds known vulnerabilities in dependencies. Uses the network to query osv.dev. Only reviewed manifests " +
                    "and lock files are checked; exit code 128 means there were none.",
        ),
    )
