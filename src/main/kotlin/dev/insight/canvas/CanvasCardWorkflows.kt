package dev.insight.canvas

import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.withBackgroundProgress
import dev.insight.core.withTextProgress
import dev.insight.settings.configuredPrompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

internal data class CanvasCardSummaryRequest(
    val input: CanvasSummaryInput,
    val declaration: SymbolSummarySource?,
    val refresh: Boolean,
)

/** Runs a card's requested work and publishes results on the session's model dispatcher. */
internal class CanvasCardWorkflows(
    private val id: String,
    private val model: CanvasSessionModel,
    private val scope: CoroutineScope,
    private val source: () -> CanvasSource?,
    private val summarize: suspend (CanvasCardSummaryRequest) -> String,
    private val findUsages: suspend (Int) -> CanvasUsageSearch,
    private val context: CoroutineContext = Dispatchers.EDT,
) {
    private var summaryJob: Job? = null
    private var usageJob: Job? = null
    val summarizing: Boolean get() = summaryJob?.isActive == true
    val searchingUsages: Boolean get() = usageJob?.isActive == true
    var usagesLoaded = false
        private set

    fun requestSummary(
        rootLanguage: String?,
        onChanged: (CanvasCard) -> Unit,
    ) {
        val card = model.card(id) ?: return
        val requestedSource = source()
        val text = canvasCardSummaryText(card, requestedSource)
        if (summarizing || text.isBlank()) return
        val input =
            if (card.kind == CardKind.ROOT) {
                CanvasSummaryInput(
                    CardKind.SYMBOL,
                    card.title,
                    card.filePath,
                    requestedSource?.firstLine ?: 0,
                    text,
                    symbolKind = card.rootKind.uppercase(),
                    language = rootLanguage,
                )
            } else {
                val language =
                    requestedSource
                        ?.file
                        ?.fileType
                        ?.displayName
                        ?.takeIf { it.isNotBlank() }
                CanvasSummaryInput.of(card, model.session.rootPath, model.chain(id), language)
            }
        val declaration =
            requestedSource?.takeIf { card.kind == CardKind.SYMBOL && !card.wholeFile }?.let {
                it.summarySpan?.summarySource(it.path, it.text)
            }
        val request = CanvasCardSummaryRequest(input, declaration, refresh = card.summary != null || card.summaryError != null)
        // Assign the job before running it, since the dispatcher can enter the coroutine immediately.
        summaryJob =
            scope.launch(context, start = CoroutineStart.LAZY) {
                try {
                    val result = summarizeResult(request)
                    ensureActive()
                    if (source() === requestedSource) {
                        model.setSummary(id, result.getOrNull(), result.exceptionOrNull()?.message)
                    }
                } finally {
                    if (summaryJob === coroutineContext.job) {
                        summaryJob = null
                        model.card(id)?.let(onChanged)
                    }
                }
            }
        summaryJob?.start()
        model.card(id)?.let(onChanged)
    }

    fun searchUsages(
        target: Int,
        onResult: (Result<CanvasUsageSearch>) -> Unit,
        onFinished: () -> Unit,
    ) {
        if (searchingUsages || usagesLoaded) return
        val requestedSource = source()
        usageJob =
            scope.launch(context, start = CoroutineStart.LAZY) {
                try {
                    val result =
                        try {
                            Result.success(findUsages(target))
                        } catch (e: Throwable) {
                            if (e is CancellationException || e is ControlFlowException) throw e
                            LOG.warn("Unable to find canvas usages", e)
                            Result.failure(e)
                        }
                    ensureActive()
                    if (source() === requestedSource && model.card(id) != null) {
                        usagesLoaded = result.isSuccess
                        onResult(result)
                    }
                } finally {
                    if (usageJob === coroutineContext.job) {
                        usageJob = null
                        onFinished()
                    }
                }
            }
        usageJob?.start()
    }

    /** Drops work and usage results when the source is replaced or the card is disposed. */
    fun reset() {
        val summary = summaryJob
        val usage = usageJob
        summaryJob = null
        usageJob = null
        usagesLoaded = false
        summary?.cancel()
        usage?.cancel()
    }

    private suspend fun summarizeResult(request: CanvasCardSummaryRequest): Result<String> =
        try {
            Result.success(summarize(request))
        } catch (e: CanvasSummaryException) {
            LOG.info("Canvas card summary failed: ${e.message}", e.cause)
            Result.failure(e)
        } catch (e: Throwable) {
            if (e is CancellationException || e is ControlFlowException) throw e
            LOG.warn("Canvas card summary failed", e)
            Result.failure(CanvasSummaryException("The summary failed: ${e.message ?: e.javaClass.simpleName}. See the IDE log.", e))
        }

    private companion object {
        val LOG = logger<CanvasCardWorkflows>()
    }
}

/** The root's source is kept by the controller. Other cards summarize their saved excerpt. */
internal fun canvasCardSummaryText(
    card: CanvasCard,
    source: CanvasSource?,
): String = if (card.kind == CardKind.ROOT) source?.text.orEmpty() else card.text

internal suspend fun summarizeCanvasCard(
    project: Project,
    services: CanvasSessionServices,
    request: CanvasCardSummaryRequest,
): String =
    withBackgroundProgress(project, "Summarizing ${request.input.name.orEmpty()}") {
        withTextProgress { report ->
            withContext(Dispatchers.Default) {
                val declaration = request.declaration
                val symbolSummaries = services.symbolSummaries
                if (declaration != null && symbolSummaries != null) {
                    symbolSummaries.summarize(declaration, services.complete, request.refresh, report)
                } else {
                    val complete = withContext(Dispatchers.IO) { services.complete() }
                    CanvasSummarizer(
                        complete,
                        configuredPrompts(),
                        tools = services.summaryTools(),
                        maxContextChars = services.maxContextChars(),
                    ).summarize(request.input, report)
                }
            }
        }
    }
