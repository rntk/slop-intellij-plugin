package dev.insight.review

import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import dev.insight.agent.ChatTool
import dev.insight.agent.ToolCallEvent
import dev.insight.agent.ToolChatRunner
import dev.insight.agent.ToolInputException
import dev.insight.agent.ToolRegistry
import dev.insight.agent.applyTo
import dev.insight.core.WHITESPACE_RUN
import dev.insight.llm.CompletionFn
import dev.insight.llm.JsonSchemas
import dev.insight.llm.LlmApiException
import dev.insight.llm.LlmContextLimitException
import dev.insight.llm.LlmTruncatedException
import dev.insight.llm.completeJson
import dev.insight.llm.forEachConcurrently
import dev.insight.llm.parseJsonObjectLeniently
import dev.insight.model.ReviewSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private val LOG = logger<ReviewTopics>()

/** One hierarchical subject per reviewed file. File boundaries and coverage belong to code. */
data class ReviewTopics(
    val files: List<ReviewSource>,
    val labels: Map<String, String> = emptyMap(),
) {
    val complete: Boolean get() = files.all { it.path in labels }

    // Computed once per value; delegated properties are not part of the data class's equality.
    val groups: Map<String, List<String>> by lazy {
        files
            .sortedBy { it.path }
            .filter { it.path in labels }
            .groupBy({ labels.getValue(it.path) }, { it.path })
            .toSortedMap()
    }

    /** Built on first use and handed to the next value by [assign], which keeps the same files. */
    @Volatile private var knownFiles: Map<String, ReviewSource>? = null
    private val byPath: Map<String, ReviewSource> get() = knownFiles ?: files.associateBy { it.path }.also { knownFiles = it }

    /** [spellingKey] of a label to its first-assigned spelling; built on first use and extended by [assign] like [knownFiles]. */
    @Volatile private var knownSpellings: Map<String, String>? = null
    private val spellings: Map<String, String>
        get() =
            knownSpellings ?: HashMap<String, String>().also { index ->
                for (value in labels.values) index.putIfAbsent(spellingKey(value), value)
                knownSpellings = index
            }

    private constructor(
        files: List<ReviewSource>,
        labels: Map<String, String>,
        byPath: Map<String, ReviewSource>,
        spellings: Map<String, String>?,
    ) : this(files, labels) {
        knownFiles = byPath
        knownSpellings = spellings
    }

    fun assign(
        path: String,
        label: String,
    ): ReviewTopics {
        if (path !in byPath) throw ToolInputException("$path is not included in this review")
        val normalized =
            normalizeTopic(label) ?: throw ToolInputException("A topic needs 2–5 nonempty levels of at most 60 characters each")
        val index = spellings
        val key = spellingKey(normalized)
        val canonical = index[key] ?: normalized
        val next =
            when {
                // Replacing a label may drop the only use of a spelling; rebuild the index on next use instead.
                path in labels -> null
                key in index -> index
                else -> HashMap(index).apply { put(key, canonical) }
            }
        return ReviewTopics(files, labels + (path to canonical), byPath, next)
    }

    /** The file at [path], or null; indexed once and handed on by [assign] like [knownFiles]. */
    internal fun file(path: String): ReviewSource? = byPath[path]

    fun retainedIn(next: List<ReviewSource>): ReviewTopics {
        val old = files.associateBy { it.path }
        val unchanged = next.mapTo(HashSet()) { it.path to it.fingerprint }
        return ReviewTopics(next, labels.filterKeys { path -> old[path]?.let { (path to it.fingerprint) in unchanged } == true })
    }
}

/** A rail card: files [first]..[last] of the outline share the topic's first `level + 1` levels. */
data class TopicNode(
    val level: Int,
    val path: List<String>,
    val first: Int,
    val last: Int,
) {
    val name: String get() = path.last()
    val fullPath: String get() = path.joinToString(" > ")

    /** Case-insensitive, like topic reuse; keeps selection across renders. */
    val identity: String get() = fullPath.lowercase()
    val size: Int get() = last - first + 1
}

/**
 * The review as one document: files grouped by topic, broad to specific, then by path, so every topic level covers a
 * contiguous run of files and its card can span exactly their diffs, or their rows in the hierarchy. Files still awaiting a topic come last.
 */
class TopicOutline(
    val files: List<ReviewSource>,
    val nodes: List<TopicNode>,
    val labeled: Int,
) {
    val depth: Int get() = (nodes.maxOfOrNull { it.level } ?: -1) + 1
    val pending: IntRange? get() = (labeled until files.size).takeUnless { it.isEmpty() }
    private val starts by lazy { nodes.associateBy { it.level to it.first } }

    /**
     * The direct entries of [parent], or the top-level topics for null, in outline order: child topics and the files whose
     * topic ends at [parent]. Files awaiting a topic belong to no node.
     */
    fun children(parent: TopicNode?): List<TopicEntry> {
        val level = parent?.let { it.level + 1 } ?: 0
        val range = parent?.let { it.first..it.last } ?: (0 until labeled)
        val entries = mutableListOf<TopicEntry>()
        var index = range.first
        while (index <= range.last) {
            val child = starts[level to index]
            if (child != null) {
                entries += TopicEntry.Topic(child)
                index = child.last + 1
            } else {
                entries += TopicEntry.File(index++)
            }
        }
        return entries
    }
}

sealed interface TopicEntry {
    data class Topic(
        val node: TopicNode,
    ) : TopicEntry

    /** An index into [TopicOutline.files]. */
    data class File(
        val index: Int,
    ) : TopicEntry
}

internal fun topicOutline(topics: ReviewTopics): TopicOutline {
    val files = topics.files.distinctBy { it.path }
    val parts = topics.labels.mapValues { (_, label) -> label.split(" > ") }

    fun key(
        path: String,
        levels: Int,
    ) = parts.getValue(path).take(levels).map { it.lowercase() }
    // Element-wise order keeps every shared prefix contiguous, whatever characters the levels contain.
    val byLevels =
        Comparator<ReviewSource> { a, b ->
            val x = key(a.path, Int.MAX_VALUE)
            val y = key(b.path, Int.MAX_VALUE)
            x.zip(y).firstNotNullOfOrNull { (p, q) -> p.compareTo(q).takeIf { it != 0 } } ?: x.size.compareTo(y.size)
        }
    val labeled = files.filter { it.path in parts }.sortedWith(byLevels.thenBy { it.path })
    val nodes = mutableListOf<TopicNode>()
    for (level in 0 until (parts.values.maxOfOrNull { it.size } ?: 0)) {
        var start = 0
        while (start < labeled.size) {
            val path = parts.getValue(labeled[start].path)
            if (path.size <= level) {
                start++
                continue
            }
            val prefix = key(labeled[start].path, level + 1)
            var end = start
            while (end + 1 < labeled.size &&
                parts.getValue(labeled[end + 1].path).size > level &&
                key(labeled[end + 1].path, level + 1) == prefix
            ) {
                end++
            }
            nodes += TopicNode(level, path.take(level + 1), start, end)
            start = end + 1
        }
    }
    return TopicOutline(labeled + files.filter { it.path !in parts }.sortedBy { it.path }, nodes, labeled.size)
}

internal fun normalizeTopic(value: String): String? {
    val parts = value.split('>').map { it.trim().replace(WHITESPACE_RUN, " ") }
    if (parts.size !in 2..5 || parts.any { it.isEmpty() || it.length > 60 || ':' in it || it.any(Char::isISOControl) }) return null
    return parts.joinToString(" > ")
}

data class ReviewTopicsRun(
    val topics: ReviewTopics,
    val requests: Int,
    val error: String?,
)

/**
 * What a topic request shows of one file: [fields] follow the shared focus and vocabulary in the request JSON.
 * [cut] means the evidence is incomplete, so the request gets the read tool when there is one.
 */
internal data class TopicEvidence(
    val fields: Map<String, Any?>,
    val cut: Boolean,
)

/**
 * Deterministic file order, bounded retries, incremental saves and a shared vocabulary of already assigned paths.
 * With [concurrency] above one, files are classified in parallel; each request sees the vocabulary saved when it started.
 */
class ReviewTopicGenerator internal constructor(
    private val complete: CompletionFn,
    readTool: ChatTool?,
    patchChars: Int = 12_000,
    private val attempts: Int = 5,
    private val prompts: TopicPrompts,
    private val evidence: (ReviewSource, ReviewTopics) -> TopicEvidence,
    private val concurrency: Int = 1,
    maxContextChars: Int = 48_000,
    /** Input allowance for the actual output budget, recalculated after truncation. */
    private val contextCharsForOutput: (Int) -> Int = { maxContextChars },
    /** Tools offered beside [readTool] when the evidence is cut, such as project file listing and reading. */
    extraTools: List<ChatTool> = emptyList(),
    private val maxToolRounds: Int = 100,
    /** Tools the model may load with search_tools when the evidence is cut, instead of receiving their schemas up front. */
    registry: ToolRegistry? = null,
) {
    private val tools = prompts.tools.applyTo(listOfNotNull(readTool) + extraTools)
    private val registry = registry?.let { prompts.tools.applyTo(it) }
    private val offersTools = tools.isNotEmpty() || this.registry?.tools?.isNotEmpty() == true

    init {
        require(patchChars > 0 && attempts > 0 && concurrency > 0 && maxToolRounds >= 0)
    }

    suspend fun run(
        start: ReviewTopics,
        focus: String,
        save: suspend (String, String) -> ReviewTopics,
        onToolCall: suspend (ToolCallEvent) -> Unit = {},
        onProgress: suspend (Int, Int) -> Unit = { _, _ -> },
        /** Every accepted answer with its file path, before the topic is saved; lets callers keep fields beside the topic. */
        onAnswer: suspend (String, JsonObject) -> Unit = { _, _ -> },
    ): ReviewTopicsRun {
        var current = start
        val requests = AtomicInteger()
        val error = AtomicReference<String?>()
        val mutex = Mutex()
        val counted: CompletionFn = {
            requests.incrementAndGet()
            complete(it)
        }
        onProgress(current.labels.size, current.files.size)

        suspend fun visit(file: ReviewSource) {
            // The topics saved so far, including the vocabulary this file's requests offer.
            val seen = mutex.withLock { current }
            if (file.path in seen.labels) return
            val (topic, answer) = classify(file, seen, focus, counted, onToolCall, error) ?: return
            // Save outside the retry handler: stale snapshots must terminate the run immediately.
            mutex.withLock {
                onAnswer(file.path, answer)
                current = save(file.path, topic)
                onProgress(current.labels.size, current.files.size)
            }
        }
        val files = start.files.sortedBy { it.path }
        if (concurrency == 1) files.forEach { visit(it) } else forEachConcurrently(files, concurrency) { visit(it) }
        return ReviewTopicsRun(current, requests.get(), error.get().takeUnless { current.complete })
    }

    /** The topic of [file] with the answer it came from, or null once its attempts are spent; [error] keeps the last failure. */
    private suspend fun classify(
        file: ReviewSource,
        seen: ReviewTopics,
        focus: String,
        counted: CompletionFn,
        onToolCall: suspend (ToolCallEvent) -> Unit,
        error: AtomicReference<String?>,
    ): Pair<String, JsonObject>? {
        // The output allowance includes reasoning, even though the final label is tiny.
        // Keep the raised budget across retries instead of restarting at the original limit.
        var outputBudget = dev.insight.llm.DEFAULT_OUTPUT_TOKENS
        repeat(attempts) {
            currentCoroutineContext().ensureActive()
            val topic =
                try {
                    val shown = evidence(file, seen)
                    val messages = topicMessages(prompts, shown, seen, focus)
                    val budgeted: CompletionFn = { request ->
                        counted(request.copy(maxTokens = outputBudget))
                    }
                    val answer =
                        if (shown.cut && offersTools) {
                            val reply =
                                ToolChatRunner(
                                    budgeted,
                                    tools,
                                    maxToolRounds = maxToolRounds,
                                    maxContextChars = contextCharsForOutput(outputBudget),
                                    evictionTarget = 0.75,
                                    registry = registry,
                                ).run(messages, onToolCall)
                            parseJsonObjectLeniently(reply.reply) ?: throw
                                if (reply.finishReason ==
                                    dev.insight.llm.FinishReason.TRUNCATED
                                ) {
                                    LlmTruncatedException("Topic answer was truncated")
                                } else {
                                    IOException("Topic answer is not JSON")
                                }
                        } else {
                            completeJson(
                                budgeted,
                                messages.first().content,
                                messages.last().content,
                                SCHEMA,
                                maxTokens = outputBudget,
                                attempts = 1,
                                retryTruncated = false,
                            )
                        }
                    (decode(answer) ?: throw IllegalStateException("Topic answer needs a valid 2–5 level path")) to answer
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LlmContextLimitException) {
                    // A local configuration limit cannot be fixed by repeating this attempt.
                    throw e
                } catch (e: LlmApiException) {
                    throw e
                } catch (e: IOException) {
                    LOG.warn("Topic request failed", e)
                    error.set(e.message ?: e.javaClass.simpleName)
                    if (e is LlmTruncatedException) outputBudget = (outputBudget * 2).coerceAtMost(32768)
                    null
                } catch (e: Exception) {
                    LOG.warn("Topic request failed", e)
                    error.set(e.message ?: e.javaClass.simpleName)
                    null
                }
            if (topic != null) return topic
        }
        return null
    }

    companion object {
        /**
         * Bound the serialized vocabulary as well as its count; long labels must not crowd out evidence. Labels are in
         * first-assigned order, not sorted, so a new topic only appends and the prompt prefix stays cache-stable.
         */
        internal fun topicVocabulary(topics: ReviewTopics): List<String> {
            val vocabulary = mutableListOf<String>()
            var chars = 2 // JSON array brackets
            val reviewed = topics.files.mapTo(HashSet()) { it.path }
            val ordered = LinkedHashSet<String>()
            for ((path, label) in topics.labels) if (path in reviewed) ordered += label
            for (label in ordered.take(100)) {
                val size = reviewJson.toJson(label).length + 1
                if (chars + size > 8000) break
                vocabulary += label
                chars += size
            }
            return vocabulary
        }

        internal val SCHEMA = JsonSchemas.obj("topic" to JsonSchemas.string())

        internal fun decode(answer: JsonObject): String? =
            answer
                .get("topic")
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                ?.let(::normalizeTopic)
    }
}

/** The report of a Topics run, written by code: what landed on the canvas, or what is still missing and why. */
internal fun topicsReply(
    run: ReviewTopicsRun,
    empty: String = "There are no changed files to classify.",
): String {
    if (run.topics.files.isEmpty()) return empty
    return "${run.topics.groups.size} topics on the canvas · ${run.topics.labels.size} of ${run.topics.files.size} " +
        "files · ${run.requests} requests." +
        if (run.topics.complete) {
            ""
        } else {
            "\n\nSome files still need topics. Click Continue on the Topics page." +
                (run.error?.let { " Last failure: ${it.take(300)}" } ?: "")
        }
}

/** The report of a Grouping run; see [topicsReply]. */
internal fun groupingReply(
    run: ReviewTopicsRun,
    empty: String = "There are no changed files to group.",
): String {
    if (run.topics.files.isEmpty()) return empty
    return "${run.topics.groups.size} groups on the canvas · ${run.topics.labels.size} of ${run.topics.files.size} " +
        "files · ${run.requests} requests." +
        if (run.topics.complete) {
            ""
        } else {
            "\n\nSome files still need grouping. Click Continue on the Grouping page." +
                (run.error?.let { " Last failure: ${it.take(300)}" } ?: "")
        }
}

/** The report of a Topics or [grouping] run that left files unassigned; null when it completed or had no files. */
internal fun incompleteTopicsReport(
    run: ReviewTopicsRun,
    grouping: Boolean = false,
): String? =
    when {
        run.topics.files.isEmpty() || run.topics.complete -> null
        grouping -> groupingReply(run)
        else -> topicsReply(run)
    }

/**
 * Folds [label] per code point the way [String.equals] with `ignoreCase = true` compares, so two labels share a key
 * exactly when they matched before; unlike [String.lowercase], it never expands a character (such as `İ`).
 */
internal fun spellingKey(label: String): String {
    val key = StringBuilder(label.length)
    var i = 0
    while (i < label.length) {
        val codePoint = label.codePointAt(i)
        key.appendCodePoint(Character.toLowerCase(Character.toUpperCase(codePoint)))
        i += Character.charCount(codePoint)
    }
    return key.toString()
}
