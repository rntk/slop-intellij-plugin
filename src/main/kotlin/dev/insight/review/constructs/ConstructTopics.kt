package dev.insight.review.constructs

import com.google.gson.JsonObject
import dev.insight.agent.ChatTool
import dev.insight.llm.CODE_AS_DATA
import dev.insight.llm.CompletionFn
import dev.insight.prompts.PromptTemplates
import dev.insight.review.PatchSource
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopicGenerator
import dev.insight.review.ReviewTopics
import dev.insight.review.Summary
import dev.insight.review.SummaryKind
import dev.insight.review.SummarySegment
import dev.insight.review.TopicEvidence
import dev.insight.review.buildSummaryTree

/**
 * One construct site presented as a review source, so the shared topic pipeline and topic views classify and show
 * sites instead of files. [path] names the file and line span, unique within a report; [text] is the site with a few
 * lines around it.
 */
class ConstructSiteSource internal constructor(
    override val path: String,
    val file: FileConstructs,
    val range: ConstructRange,
    /** The whole file on the site's side, or null when unavailable. */
    val fileText: String?,
    override val text: String?,
    override val fingerprint: String,
    /** 1-based line number where [text] begins in [fileText]. */
    val firstLine: Int = 1,
    /** Original file source (e.g. [dev.insight.diff.ReviewFile] or code file), if available. */
    val sourceFile: ReviewSource? = null,
) : ReviewSource {
    override val absolutePath: String get() = file.absolutePath
    override val facts: List<String> get() = listOf(range.kind.label, range.label)
}

/** The text of [source] on [side]: the before or after snapshot of a patch, else the captured text. */
fun constructSourceText(
    source: ReviewSource?,
    side: ConstructSide,
): String? =
    when (source) {
        null -> null
        is PatchSource -> if (side == ConstructSide.BEFORE) source.before else source.after
        else -> source.text
    }

/** Lines shown around a site in its source text. */
internal const val CONSTRUCT_SITE_SHOWN_CONTEXT = 3

/** Every site of [report] as an [ConstructSiteSource], in report order; [sources] supplies each file's text by path. */
fun constructSiteSources(
    report: ConstructReport,
    sources: Map<String, ReviewSource>,
): List<ConstructSiteSource> {
    val used = HashSet<String>()
    return report.files.flatMap { file ->
        file.ranges.map { range ->
            val sourceFile = sources[file.path]
            val text = constructSourceText(sourceFile, range.side)
            val base = constructSiteKey(file.path, range)
            var key = base
            var copy = 2
            while (!used.add(key)) key = "$base #${copy++}"
            val snippet =
                text?.takeIf { it.isNotEmpty() }?.let {
                    extractSnippet(
                        it,
                        range.startLine,
                        range.endLine,
                        CONSTRUCT_SITE_SHOWN_CONTEXT,
                    )
                }
            ConstructSiteSource(
                key,
                file,
                range,
                text,
                snippet?.text ?: range.summary,
                rankCaseId(file, range, text),
                firstLine = snippet?.firstLine ?: 1,
                sourceFile = sourceFile,
            )
        }
    }
}

/** `path:start-end`, with the removed side marked, as the site's name in topic views. */
internal fun constructSiteKey(
    path: String,
    range: ConstructRange,
): String = "$path:${range.startLine}-${range.endLine}" + if (range.side == ConstructSide.BEFORE) " (removed)" else ""

/** Lines before and after a site shown to the model, the numbered lines it sees at most, and the file head it sees. */
internal const val CONSTRUCT_TOPIC_CONTEXT_LINES = 20
internal const val CONSTRUCT_TOPIC_MAX_LINES = 160
internal const val CONSTRUCT_TOPIC_HEAD_LINES = 30

/**
 * What a topic request shows of one site: its file, construct, numbered code with the site marked and context around it,
 * and the head of the file when the site is further down. Always cut, so the request gets the project tools to look further.
 */
internal fun constructTopicEvidence(source: ReviewSource): TopicEvidence {
    val site = source as ConstructSiteSource
    val case = buildRankCase(site.file, site.range, site.fileText, CONSTRUCT_TOPIC_CONTEXT_LINES, CONSTRUCT_TOPIC_MAX_LINES)
    val fields =
        linkedMapOf<String, Any?>(
            "path" to site.file.path,
            "construct" to "${site.range.kind.label}: ${site.range.label}",
            "lines" to "${site.range.startLine}-${site.range.endLine}",
        )
    if (site.range.side ==
        ConstructSide.BEFORE
    ) {
        fields["note"] = "The site is in removed code; the file text is the version before the change."
    }
    fields["code"] = case.code
    val text = site.fileText
    if (text != null) {
        val all = text.lines()
        fields["file_lines"] = all.size
        val firstShown = (site.range.startLine - CONSTRUCT_TOPIC_CONTEXT_LINES).coerceAtLeast(1)
        if (firstShown > 1) {
            val head = all.take(minOf(CONSTRUCT_TOPIC_HEAD_LINES, firstShown - 1))
            val width = head.size.toString().length
            fields["file_head"] =
                head.mapIndexed { index, line -> "  ${(index + 1).toString().padStart(width)} | $line" }.joinToString("\n")
        }
    }
    return TopicEvidence(fields, cut = true)
}

/** Sites classified at a time, tool rounds a site may spend reading the project, and attempts per site. */
internal const val CONSTRUCT_TOPIC_CONCURRENCY = 4
internal const val CONSTRUCT_TOPIC_TOOL_ROUNDS = 8
internal const val CONSTRUCT_TOPIC_ATTEMPTS = 3

internal val CONSTRUCT_TOPIC_SYSTEM: String by lazy {
    PromptTemplates.render(
        "construct-topic-system.md",
        mapOf(
            "CODE_AS_DATA" to CODE_AS_DATA,
        ),
    )
}

/** The shared topic pipeline with site evidence and [tools] for reading the project, such as list_files and read_file. */
internal fun constructTopicGenerator(
    complete: CompletionFn,
    tools: List<ChatTool>,
    system: String = CONSTRUCT_TOPIC_SYSTEM,
): ReviewTopicGenerator =
    ReviewTopicGenerator(
        complete,
        readTool = null,
        attempts = CONSTRUCT_TOPIC_ATTEMPTS,
        system = system,
        evidence = { source, _ -> constructTopicEvidence(source) },
        concurrency = CONSTRUCT_TOPIC_CONCURRENCY,
        extraTools = tools,
        maxToolRounds = CONSTRUCT_TOPIC_TOOL_ROUNDS,
    )

/** The reason an answer gives beside its topic, trimmed, or null. */
internal fun constructTopicReason(answer: JsonObject): String? =
    answer
        .get("reason")
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.take(600)

/** Summaries for [sites] whose only texts are the reasons the classification gave, keyed by site path. */
internal fun constructTopicReasons(
    sites: List<ReviewSource>,
    reasons: Map<String, String>,
): ReviewSummaries {
    val tree = buildSummaryTree(sites, rootLabel = "Constructs")
    val texts =
        tree.nodes
            .filter { it.kind == SummaryKind.FILE }
            .mapNotNull { node ->
                reasons[node.path]?.let { node.id to Summary(listOf(SummarySegment(it))) }
            }.toMap()
    return ReviewSummaries(tree, texts)
}

/** Topics for [sites], keeping the labels of [previous] whose sites are unchanged. */
internal fun constructTopicsFor(
    sites: List<ReviewSource>,
    previous: ReviewTopics?,
): ReviewTopics = previous?.retainedIn(sites) ?: ReviewTopics(sites)
