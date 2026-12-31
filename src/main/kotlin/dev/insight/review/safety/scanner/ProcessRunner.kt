package dev.insight.review.safety.scanner

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class ProcessSpec(
    /** The executable and its arguments, passed as they are, without a shell. */
    val command: List<String>,
    val directory: Path,
    val timeoutSeconds: Int,
    /** The most bytes kept of each of stdout and stderr. */
    val maxOutputBytes: Int,
)

data class ProcessOutcome(
    /** Null when the process was killed on timeout. */
    val exitCode: Int?,
    val stdout: String = "",
    val stderr: String = "",
    val timedOut: Boolean = false,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
)

/**
 * Runs one process to its end. Cancelling the call kills the process and its children before the call returns. A process
 * that cannot start throws [IOException].
 */
fun interface ProcessRunner {
    suspend fun run(spec: ProcessSpec): ProcessOutcome
}

/** Runs processes on this machine with the [environment], for example the user's shell environment. */
class LocalProcessRunner(
    private val environment: () -> Map<String, String> = { System.getenv() },
) : ProcessRunner {
    override suspend fun run(spec: ProcessSpec): ProcessOutcome =
        withContext(Dispatchers.IO) {
            val builder = ProcessBuilder(spec.command).directory(spec.directory.toFile())
            builder.environment().apply {
                clear()
                putAll(environment())
            }
            val process = builder.start()
            // Children are recorded while their parent lives: once it exits they can no longer be found through it.
            val children = HashSet<ProcessHandle>()
            try {
                process.outputStream.close()
                val stdout = Capture(process.inputStream, spec.maxOutputBytes)
                val stderr = Capture(process.errorStream, spec.maxOutputBytes)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(spec.timeoutSeconds.toLong())
                var timedOut = false
                while (process.isAlive) {
                    process.descendants().forEach(children::add)
                    if (System.nanoTime() >= deadline) {
                        timedOut = true
                        break
                    }
                    delay(POLL_MILLIS)
                }
                kill(process, children)
                stdout.await()
                stderr.await()
                ProcessOutcome(
                    exitCode = if (timedOut) null else process.exitValue(),
                    stdout = stdout.text(),
                    stderr = stderr.text(),
                    timedOut = timedOut,
                    stdoutTruncated = stdout.truncated,
                    stderrTruncated = stderr.truncated,
                )
            } finally {
                kill(process, children)
            }
        }

    /** Kills what is left of the process tree and waits for the process, so its directory can be deleted. */
    private fun kill(
        process: Process,
        children: MutableSet<ProcessHandle>,
    ) {
        if (process.isAlive) process.descendants().forEach(children::add)
        process.destroyForcibly()
        children.forEach { it.destroyForcibly() }
        process.waitFor(KILL_WAIT_MILLIS, TimeUnit.MILLISECONDS)
    }

    /** Drains a stream on its own thread, so a full pipe never blocks the process, and keeps the first [limit] bytes. */
    private class Capture(
        stream: InputStream,
        private val limit: Int,
    ) {
        private val kept = ByteArrayOutputStream()

        @Volatile
        var truncated = false
            private set

        private val reader =
            thread(isDaemon = true, name = "insight-scanner-output") {
                val buffer = ByteArray(BUFFER_BYTES)
                try {
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        synchronized(kept) {
                            val room = minOf(read, limit - kept.size())
                            kept.write(buffer, 0, room)
                            if (room < read) truncated = true
                        }
                    }
                } catch (_: IOException) {
                    // The stream closed under us; what was read is kept.
                }
            }

        /** Bounded, because an escaped grandchild can hold the pipe open for as long as it lives. */
        fun await() = reader.join(DRAIN_WAIT_MILLIS)

        fun text(): String = synchronized(kept) { kept.toByteArray().decodeToString() }
    }

    private companion object {
        const val POLL_MILLIS = 50L
        const val KILL_WAIT_MILLIS = 5_000L
        const val DRAIN_WAIT_MILLIS = 2_000L
        const val BUFFER_BYTES = 8192
    }
}
