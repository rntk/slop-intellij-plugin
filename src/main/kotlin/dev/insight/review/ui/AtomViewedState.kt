package dev.insight.review.ui

import dev.insight.review.ReviewSource
import dev.insight.review.ReviewedFiles
import dev.insight.review.SummarySegment
import dev.insight.review.atoms.AtomEntry

/** Partial marks live with the Atoms page for the lifetime of the review tab. */
internal class AtomViewedState {
    private data class FileState(
        val fingerprint: String,
        val revision: Int,
        val viewed: AtomFileViewed,
    )

    private val files = mutableMapOf<String, FileState>()
    private var resetRevision: Int? = null

    fun forFile(
        file: ReviewSource,
        reviewed: ReviewedFiles?,
    ): AtomFileViewed {
        if (resetRevision != reviewed?.resetRevision) {
            resetRevision = reviewed?.resetRevision
            files.clear()
        }
        val revision = reviewed?.markRevision(file.path) ?: 0
        return files[file.path]?.takeIf { it.fingerprint == file.fingerprint && it.revision == revision }?.viewed
            ?: AtomFileViewed(reviewed?.isReviewed(file.path) == true).also {
                files[file.path] = FileState(file.fingerprint, revision, it)
            }
    }
}

/** A shared file mark supplies the default until a sentence or block is changed here. */
internal class AtomFileViewed(
    val shared: Boolean,
) {
    private data class Sentence(
        val index: Int,
        val summary: SummarySegment,
    )

    private class BlockMarks(
        val default: Boolean,
    ) {
        val sentences = mutableMapOf<Sentence, Boolean>()
    }

    private var default: Boolean = shared
    private val blocks = mutableMapOf<Pair<String, String>, BlockMarks>()

    fun viewed(
        entry: AtomEntry,
        segment: Int?,
    ): Boolean? {
        val marks = blocks[entry.unit.id to entry.unit.key] ?: return default
        if (segment != null) return marks.sentences[entry.sentence(segment)] ?: marks.default
        val sentences = entry.sentenceIndices()
        if (sentences.isEmpty()) return marks.default
        val first = marks.sentences[entry.sentence(sentences.first())] ?: marks.default
        return first.takeIf { sentences.all { index -> (marks.sentences[entry.sentence(index)] ?: marks.default) == first } }
    }

    fun fileViewed(fileEntries: List<AtomEntry>): Boolean? {
        if (fileEntries.isEmpty()) return default
        val first = viewed(fileEntries.first(), null) ?: return null
        return first.takeIf { fileEntries.all { entry -> viewed(entry, null) == first } }
    }

    fun toggle(
        entry: AtomEntry,
        segment: Int?,
        fileEntries: List<AtomEntry>,
    ): Boolean? {
        val value = viewed(entry, segment) != true
        val key = entry.unit.id to entry.unit.key
        if (segment == null) {
            blocks[key] = BlockMarks(value)
        } else {
            val marks = blocks.getOrPut(key) { BlockMarks(default) }
            val sentence = entry.sentence(segment)
            if (value == marks.default) marks.sentences.remove(sentence) else marks.sentences[sentence] = value
        }
        return value.takeIf { it != shared && fileEntries.all { viewed(it, null) == value } }
    }

    fun toggleFile(fileEntries: List<AtomEntry>): Boolean {
        val value = fileViewed(fileEntries) != true
        default = value
        blocks.clear()
        return value
    }

    private fun AtomEntry.sentence(index: Int) = Sentence(index, checkNotNull(summary).segments[index])
}

internal fun AtomEntry.sentenceIndices(): List<Int> =
    summary?.segments.orEmpty().mapIndexedNotNull { index, segment -> index.takeIf { segment.text.isNotBlank() } }
