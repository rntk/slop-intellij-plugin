package dev.insight.codereview

import com.intellij.openapi.application.EDT
import dev.insight.agent.TraceFile
import dev.insight.agent.tracedFileCompletion
import dev.insight.core.withCountProgress
import dev.insight.llm.CompletionFn
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewSummarizer
import dev.insight.review.ReviewTopicGenerator
import dev.insight.review.TOPIC_SUMMARIES_MISSING
import dev.insight.review.estimateSummaryRequests
import dev.insight.review.incompleteSummariesReport
import dev.insight.review.incompleteTopicsReport
import dev.insight.review.seedTopicSummaries
import dev.insight.settings.configuredContextChars
import dev.insight.settings.configuredContextCharsForOutput
import dev.insight.settings.configuredPrompts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** Where a [CodePipelineRunner] runs. */
internal interface CodePipelineHost {
    /** Captures the review the run reads and writes, on the EDT. */
    fun captureContext(): CodeReviewContext

    /** Whether to go on with a run of [requests] requests that writes [what]; it may ask the user. */
    suspend fun confirm(
        requests: Int,
        what: String,
    ): Boolean

    /** The run starts asking the model, on the EDT. [pipelineEnded] follows, however the run ends. */
    fun pipelineStarted()

    fun pipelineEnded()
}

/** Runs the Topics, Summaries and topic summaries of one code review, saving to [state] through the captured context. */
internal class CodePipelineRunner(
    private val state: CodeReviewState,
    private val completion: suspend () -> CompletionFn,
    private val host: CodePipelineHost,
    /** Input characters a summary request may use. */
    private val summaryContextChars: () -> Int = { configuredContextChars() },
    /** Input characters a topic request may use for its output tokens; read once per run. */
    private val topicContextChars: () -> (Int) -> Int = { configuredContextCharsForOutput(48_000) },
    private val ui: CoroutineContext = Dispatchers.EDT,
    /** The current prompts; read once per run. */
    private val prompts: () -> Prompts = ::configuredPrompts,
) {
    /** Returns the run's report when it left work undone, or null when it completed, had nothing to do or was declined. */
    suspend fun run(pipeline: ReviewPipeline): String? {
        val context = withContext(ui) { host.captureContext() }
        val complete =
            tracedFileCompletion(
                { context.snapshot.files.map { TraceFile(it.path, source = it.text) } },
                completion(),
            )
        return when (pipeline) {
            ReviewPipeline.TOPICS -> classify(context, complete)
            ReviewPipeline.SUMMARIES -> summarize(context, complete, topicSummaries = false)
            ReviewPipeline.TOPIC_SUMMARIES -> summarize(context, complete, topicSummaries = true)
            else -> error("Code reviews do not run ${pipeline.label}")
        }
    }

    private suspend fun classify(
        context: CodeReviewContext,
        complete: CompletionFn,
    ): String? {
        val requests = withContext(ui) { estimateTopicRequests(state.topics) }
        if (!host.confirm(requests, "topics")) return null
        val prompts = prompts()
        val run =
            running {
                withCountProgress("Classifying files in scope…", "files classified") { onProgress ->
                    ReviewTopicGenerator(
                        complete,
                        codeReviewTools(context).single { it.definition.name == READ_CODE_TOOL },
                        prompts = CodeTopicPrompts.TOPICS.prompts(prompts),
                        evidence = codeTopicEvidence(context.snapshot) { state.summaries },
                        concurrency = CODE_TOPIC_CONCURRENCY,
                        contextCharsForOutput = topicContextChars(),
                    ).run(context.startTopics(), "", context::assignTopic, {}, onProgress)
                }
            }
        return incompleteTopicsReport(run)
    }

    private suspend fun summarize(
        context: CodeReviewContext,
        complete: CompletionFn,
        topicSummaries: Boolean,
    ): String? {
        val evidence = CodeSummaryEvidence(context.snapshot)
        val (summaries, topics) = withContext(ui) { state.summaries to state.topicSummaries }
        val requests =
            withContext(Dispatchers.Default) {
                val job = currentCoroutineContext()
                val start = if (topicSummaries) seedTopicSummaries(topics, summaries) else summaries
                estimateSummaryRequests(
                    start,
                    CODE_SUMMARY_OPTIONS,
                    evidence,
                    restartComplete = !topicSummaries,
                    checkCanceled = { job.ensureActive() },
                )
            }
        if (!host.confirm(requests, if (topicSummaries) "topic summaries" else "summaries")) return null
        val prompts = prompts()
        // Code walks the tree and batches the requests; the model only writes text, without a chat history or tool loop.
        val run =
            running {
                withCountProgress("Summarizing the code…", "summaries") { onProgress ->
                    codeSummarizer(complete, evidence, prompts, summaryContextChars())
                        .run(
                            if (topicSummaries) context.startTopicSummaries() else context.startSummaries(),
                            "",
                            if (topicSummaries) context::summarizeTopics else context::summarize,
                            {},
                            onProgress,
                        )
                }
            }
        return if (topicSummaries) incompleteSummariesReport(run, TOPIC_SUMMARIES_MISSING) else incompleteSummariesReport(run)
    }

    private suspend fun <T> running(run: suspend () -> T): T {
        withContext(ui) { host.pipelineStarted() }
        try {
            return run()
        } finally {
            withContext(NonCancellable + ui) { host.pipelineEnded() }
        }
    }
}

/** Writes code summaries from [evidence], as the Summaries pipeline and the summaries of single files both do. */
internal fun codeSummarizer(
    complete: CompletionFn,
    evidence: CodeSummaryEvidence,
    prompts: Prompts,
    maxContextChars: Int = configuredContextChars(),
) = ReviewSummarizer(complete, null, prompts, CODE_SUMMARY_OPTIONS, evidence, maxContextChars = maxContextChars)
