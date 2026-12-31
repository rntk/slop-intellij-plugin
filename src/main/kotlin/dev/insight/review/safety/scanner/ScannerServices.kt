package dev.insight.review.safety.scanner

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.project.Project
import com.intellij.util.EnvironmentUtil

/** The runner for [project], with the user's shell environment, so tools on the shell's PATH are found. */
fun scannerRunner(project: Project): ScannerRunner =
    ScannerRunner(
        processes = LocalProcessRunner { EnvironmentUtil.getEnvironmentMap() },
        isTrusted = { TrustedProjects.isProjectTrusted(project) },
        findExecutable = { findExecutable(it, EnvironmentUtil.getValue("PATH")) },
    )

/** Whether [executable] can be run: found on PATH, or an existing absolute path. Does disk I/O, so call off the EDT. */
fun isExecutableAvailable(executable: String): Boolean = findExecutable(executable, EnvironmentUtil.getValue("PATH")) != null
