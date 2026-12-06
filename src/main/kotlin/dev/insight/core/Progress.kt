package dev.insight.core

import com.intellij.platform.util.progress.reportSequentialProgress
import java.util.concurrent.atomic.AtomicInteger

private const val PROGRESS_STEPS = 1000

/** Runs a pipeline that reports "[done] of [total] [unit]" under [text] as it goes. */
internal suspend fun <R> withCountProgress(
    text: String,
    unit: String,
    run: suspend (onProgress: suspend (Int, Int) -> Unit) -> R,
): R = withPhaseProgress(text, unit) { onProgress -> run { done, total -> onProgress(text, done, total) } }

/** Like [withCountProgress], for pipelines that name the current phase; it replaces [text] once reported. */
internal suspend fun <R> withPhaseProgress(
    text: String,
    unit: String,
    run: suspend (onProgress: (phase: String, done: Int, total: Int) -> Unit) -> R,
): R =
    withFractionProgress(text) { onProgress ->
        run { phase, done, total ->
            val label = if (total > 0) "$phase — $done of $total $unit".trimEnd() else phase
            onProgress(label, if (total > 0) done.toDouble() / total else null)
        }
    }

/** Runs a coroutine block with indeterminate text-only progress reporting. */
internal suspend fun <R> withTextProgress(
    initialText: String? = null,
    run: suspend (onText: (String) -> Unit) -> R,
): R =
    reportSequentialProgress { reporter ->
        if (initialText != null) reporter.indeterminateStep(initialText)
        run { text -> reporter.indeterminateStep(text) }
    }

/** Runs a coroutine block with monotonic fractional or indeterminate progress reporting. */
internal suspend fun <R> withFractionProgress(
    initialText: String? = null,
    run: suspend (onProgress: (text: String, fraction: Double?) -> Unit) -> R,
): R =
    reportSequentialProgress(PROGRESS_STEPS) { reporter ->
        if (initialText != null) reporter.indeterminateStep(initialText)
        val reached = AtomicInteger(0)
        run { text, fraction ->
            if (fraction == null) {
                reporter.indeterminateStep(text)
            } else {
                val target = (fraction.coerceIn(0.0, 1.0) * PROGRESS_STEPS).toInt()
                while (true) {
                    val current = reached.get()
                    if (target <= current) {
                        reporter.indeterminateStep(text)
                        break
                    }
                    if (reached.compareAndSet(current, target)) {
                        reporter.nextStep(target, text)
                        break
                    }
                }
            }
        }
    }
