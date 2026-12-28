package dev.insight.review.atoms

import dev.insight.llm.CompletionFn
import dev.insight.model.ReviewSource
import dev.insight.prompts.Prompts
import dev.insight.review.ReviewTopicGenerator
import dev.insight.review.ReviewTopics
import dev.insight.review.TopicEvidence

/** Classifies the units in an atom plan, storing assignments by content key so row shifts keep their labels. */
internal class AtomTopicWorkflow(
    complete: CompletionFn,
    prompts: Prompts,
) {
    private val generator =
        ReviewTopicGenerator(
            complete,
            readTool = null,
            prompts = AtomTopicPrompts.TOPICS.prompts(prompts),
            evidence = { source, _ -> (source as UnitSource).evidence() },
        )

    suspend fun run(
        files: List<ReviewSource>,
        atoms: AtomSummaries,
        saved: Map<String, String>,
        fileTopics: Map<String, String>,
        save: suspend (String, String) -> Unit,
        onProgress: suspend (Int, Int) -> Unit = { _, _ -> },
    ): String? {
        val sources =
            files
                .flatMap { file ->
                    val plan = atoms.file(file.path)
                    plan.units.map { UnitSource(file, it, plan.summary(it.id)?.text, fileTopics[file.path]) }
                }.distinctBy { it.path }
        var topics = ReviewTopics(sources, sources.mapNotNull { source -> saved[source.path]?.let { source.path to it } }.toMap())
        val result =
            generator.run(
                topics,
                "",
                save = { key, label ->
                    topics = topics.assign(key, label)
                    save(key, topics.labels.getValue(key))
                    topics
                },
                onProgress = onProgress,
            )
        return if (result.topics.complete) null else result.error ?: "Some atom topics could not be generated."
    }

    private class UnitSource(
        private val file: ReviewSource,
        private val unit: AtomUnit,
        private val summary: String?,
        private val fileTopic: String?,
    ) : ReviewSource by file {
        override val path: String get() = unit.key
        override val fingerprint: String get() = unit.key

        fun evidence(): TopicEvidence = atomTopicEvidence(file.path, unit, summary, fileTopic)
    }
}

/** What a topic request shows of [unit]: its file, the topic of that file, its summary and excerpts of its atoms. */
internal fun atomTopicEvidence(
    path: String,
    unit: AtomUnit,
    summary: String?,
    fileTopic: String?,
): TopicEvidence {
    // Reserve space for each member of a merged unit, even when its first hunk or declaration is large.
    val charsPerAtom = 12_000 / unit.atoms.size
    return TopicEvidence(
        mapOf(
            "path" to path,
            "file_topic" to fileTopic,
            "summary" to summary?.take(2_000),
            "atoms" to
                unit.atoms.map { atom ->
                    mapOf("kind" to atom.kind.wire, "label" to atom.label, "excerpt" to atom.text.take(charsPerAtom))
                },
        ),
        cut = unit.atoms.any { it.textLength > charsPerAtom },
    )
}
