package dev.insight.apilog

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.io.FileUtil
import dev.insight.core.ApiTrafficLog
import dev.insight.storage.InsightPaths
import java.nio.file.Files
import java.nio.file.Path

/** The API traffic logs and the one definition of their file names. */
internal enum class ApiLogKind(
    val fileName: String,
) {
    LLM(InsightPaths.LLM_LOG),
    DECISIONS(InsightPaths.DECISIONS_LOG),
}

/**
 * Application-wide raw traffic logs, stored under the IDE system directory so they survive restarts.
 *
 * The bodies hold full prompts and responses, including project source code, so they deliberately do not live under
 * the IDE log directory: users zip that folder and attach it to bug reports.
 */
object ApiLogs {
    private val LOG = logger<ApiLogs>()

    // A log publishes its loaded history under the same lock used to delete an unopened log.
    private val initializationLock = Any()

    val directory: Path get() = InsightPaths.apiLogDir(InsightPaths.systemDir())

    /** One traffic log: its file comes from [ApiLogKind], for both opening the log and deleting it unopened. */
    private class LogSpec(
        val kind: ApiLogKind,
        private val open: (Path) -> ApiTrafficLog,
    ) {
        val file: Path get() = directory.resolve(kind.fileName)
        val log: Lazy<ApiTrafficLog> =
            lazy(initializationLock) {
                legacyCleanup
                open(file)
            }

        /** Clears the log without loading a large uninitialized file into memory. */
        fun clearHistory() {
            val loaded =
                synchronized(initializationLock) {
                    if (!log.isInitialized()) {
                        Files.deleteIfExists(file)
                        return
                    }
                    log.value
                }
            loaded.clear()
        }
    }

    private val llmSpec =
        LogSpec(ApiLogKind.LLM) {
            // LLM bodies carry whole prompts and tool schemas, so keep a shorter history.
            ApiTrafficLog("LLM", it, maxEntries = 300, recordingEnabled = ::recordingEnabled)
        }
    private val decisionsSpec =
        LogSpec(ApiLogKind.DECISIONS) {
            ApiTrafficLog("Decisions", it, recordingEnabled = ::recordingEnabled)
        }
    val llm: ApiTrafficLog by llmSpec.log
    val decisions: ApiTrafficLog by decisionsSpec.log

    private fun spec(kind: ApiLogKind) =
        when (kind) {
            ApiLogKind.LLM -> llmSpec
            ApiLogKind.DECISIONS -> decisionsSpec
        }

    /** The file of the [kind] log, whether or not it was opened. */
    internal fun file(kind: ApiLogKind): Path = spec(kind).file

    /** Clears the [kind] log without loading a large uninitialized file into memory. */
    internal fun clear(kind: ApiLogKind) = spec(kind).clearHistory()

    private fun recordingEnabled(): Boolean = service<ApiTrafficRecording>().recordApiTraffic

    // Runs with the first log load (off the EDT, like the file reads), not on object init, which the panel triggers on the EDT.
    private val legacyCleanup by lazy { deleteLegacyDirectory(Path.of(PathManager.getLogPath(), InsightPaths.API_LOG_DIR)) }

    /** Earlier versions wrote the logs under the IDE log directory; remove them once, without migrating. Never throws. */
    internal fun deleteLegacyDirectory(legacy: Path) {
        try {
            if (Files.exists(legacy) && !FileUtil.delete(legacy.toFile())) LOG.warn("Could not delete legacy API traffic logs $legacy")
        } catch (e: Exception) {
            LOG.warn("Could not delete legacy API traffic logs $legacy", e)
        }
    }
}
