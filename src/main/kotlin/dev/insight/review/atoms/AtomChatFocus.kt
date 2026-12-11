package dev.insight.review.atoms

import dev.insight.InsightBundle
import dev.insight.core.Hashing
import dev.insight.review.Summary
import org.jetbrains.annotations.PropertyKey

/** How much of the review an Atoms chat is about, from one summary sentence up to everything the page shows. */
enum class AtomChatLevel(
    @param:PropertyKey(resourceBundle = "messages.InsightBundle") private val labelKey: String,
) {
    SENTENCE("atoms.chat.level.sentence"),
    BLOCK("atoms.chat.level.atom"),
    FILE("atoms.chat.level.file"),
    TOPIC("atoms.chat.level.topic"),
    REVIEW("atoms.chat.level.review"),
    ;

    val label: String get() = InsightBundle.message(labelKey)
}

/**
 * What an Atoms chat is about: an immutable snapshot of the part the reader asked from, taken when the chat was opened. [key]
 * names the conversation; it follows the content, so a part whose code or summary changed starts a fresh chat.
 */
sealed class AtomChatFocus {
    abstract val key: String
    abstract val level: AtomChatLevel

    /** The part's name, such as a declaration, hunk or file. */
    abstract val title: String

    /** The files the part covers, in reading order. */
    abstract val paths: List<String>

    /** The level as a reader names it here, such as "Hunk" or "Group". */
    open val levelLabel: String get() = level.label

    /** One summary sentence of [unit], at [segment], with the rows it cites. */
    data class Sentence(
        val unit: AtomUnit,
        val segment: Int,
        val summary: Summary?,
    ) : AtomChatFocus() {
        val sentence: String =
            summary
                ?.segments
                ?.getOrNull(segment)
                ?.text
                ?.trim()
                .orEmpty()

        /** The rows the sentence cites, in row order; empty when it cites none. */
        val cited: List<IntRange> = summary?.citedRows(segment).orEmpty()
        override val key: String = "sentence:${unit.path}#${Hashing.sha256(unit.key, segment.toString(), sentence)}"
        override val level get() = AtomChatLevel.SENTENCE
        override val title: String get() = unit.label
        override val paths: List<String> get() = listOf(unit.path)
    }

    /** One atom unit, such as a hunk or a declaration, with its whole summary. */
    data class Block(
        val unit: AtomUnit,
        val summary: Summary?,
    ) : AtomChatFocus() {
        override val key: String = "block:${unit.path}#${unit.key}"
        override val level get() = AtomChatLevel.BLOCK
        override val title: String get() = unit.label
        override val paths: List<String> get() = listOf(unit.path)
        override val levelLabel: String get() = atomKindLabel(unit.kind)
    }

    /** One file with its atoms and, when written, its file summary. */
    data class File(
        val path: String,
        val entries: List<AtomEntry>,
        val summary: String?,
    ) : AtomChatFocus() {
        override val key: String = "file:$path"
        override val level get() = AtomChatLevel.FILE
        override val title: String get() = path.substringAfterLast('/')
        override val paths: List<String> get() = listOf(path)
    }

    /** A topic or group of the rail: its files, their atoms, and its summary when written. */
    data class Topic(
        val id: String,
        override val title: String,
        /** Where the topic sits in the outline, such as "Parent › Child". */
        val outline: String,
        val files: List<String>,
        val entries: Map<String, List<AtomEntry>>,
        val summary: String?,
        /** "Topic" or "Group", as the page groups its files. */
        val noun: String = AtomChatLevel.TOPIC.label,
    ) : AtomChatFocus() {
        override val key: String = keyOf(id)
        override val level get() = AtomChatLevel.TOPIC
        override val paths: List<String> get() = files
        override val levelLabel: String get() = noun

        companion object {
            /** The chat key of the topic or group [id], without building its focus. */
            fun keyOf(id: String) = "topic:$id"
        }
    }

    /** Everything the page shows: a whole review or the scope it is narrowed to. */
    data class Review(
        /** The scope's name; null for the whole review. */
        val scope: String?,
        val files: List<String>,
        val entries: Map<String, List<AtomEntry>>,
    ) : AtomChatFocus() {
        override val key: String = "review:${scope.orEmpty()}"
        override val level get() = AtomChatLevel.REVIEW
        override val title: String get() = scope ?: InsightBundle.message("atoms.header.whole")
        override val paths: List<String> get() = files
    }
}

/** A unit's kind as a reader names it. */
fun atomKindLabel(kind: AtomKind): String =
    InsightBundle.message(
        when (kind) {
            AtomKind.HUNK -> "atoms.chat.kind.hunk"
            AtomKind.DECLARATION -> "atoms.chat.kind.declaration"
            AtomKind.FILE -> "atoms.chat.kind.file"
            AtomKind.REST -> "atoms.chat.kind.rest"
        },
    )
