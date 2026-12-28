package dev.insight.diff

import com.intellij.openapi.diagnostic.logger
import dev.insight.core.LatestRun
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive

private val LOG = logger<ReviewRepositoriesLoader>()

/** Finds the repositories the Start page offers; a newer [load] replaces an older one. Call it on the thread of [scope]. */
internal class ReviewRepositoriesLoader(
    private val scope: CoroutineScope,
    private val discover: suspend () -> List<ReviewRepository>,
    private val onFound: (List<ReviewRepository>) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val runs = LatestRun()

    fun load() =
        runs.begin().launch(scope) {
            try {
                ensureActive()
                runCatchingReported(LOG, "Repository discovery failed") {
                    onFound(discover())
                }.onFailure {
                    onError(describeFailure(it))
                }
            } catch (e: CancellationException) {
                ensureActive()
                onError("Repository discovery cancelled. Refresh to retry.")
                throw e
            }
        }
}
