package dev.insight.codereview

import dev.insight.review.ReviewSource
import java.io.IOException
import java.io.UncheckedIOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** One source file of the Document view: its whole text, shown as is, and its classified atoms top to bottom. */
internal class DeepTopicDocumentFile(
    val filePath: String,
    val absolutePath: String,
    val text: String,
    val atoms: List<DeepTopicSource>,
) {
    /** The atom whose lines hold [line], or null for lines between declarations. */
    fun atomAt(line: Int): DeepTopicSource? = atoms.firstOrNull { line in it.lines }
}

/**
 * A rail card: a run of [atoms] adjacent in [file] whose topics share their first `level + 1` levels, [path]. A null [path]
 * holds atoms still awaiting a topic. Lines between the atoms, such as blank lines and comments, do not break a run.
 */
internal data class DeepTopicSpan(
    val file: Int,
    val level: Int,
    val path: List<String>?,
    val atoms: List<DeepTopicSource>,
) {
    // Computed once: hit testing and painting read these for every card.
    val lines: IntRange = atoms.first().lines.first..atoms.maxOf { it.lines.last }

    /** Equal to the [dev.insight.review.TopicNode.identity] of the topic, so selection is shared with the other views. */
    val identity: String? = path?.joinToString(" > ")?.lowercase()
    val key: String = "$file:$level:${lines.first}"
}

/**
 * The file texts a Document view shows, read off the EDT with [load] before its document is built and kept while it is
 * shown, so rebuilding it for a new label or fold reads nothing. The document on screen holds the same strings.
 */
internal class DeepTopicTexts {
    private class Loaded(
        val source: ReviewSource?,
        val text: String,
        val available: Boolean,
    )

    private val loaded = ConcurrentHashMap<String, Loaded>()

    private fun current(atom: DeepTopicSource): Loaded? =
        loaded[atom.absolutePath]?.takeIf {
            // An unavailable file is tried again once a reload replaces it, even with equal content.
            if (it.available) it.source == atom.sourceFile else it.source === atom.sourceFile
        }

    /** The text of [atom]'s file, or why it is unavailable; null when it is not loaded. */
    fun text(atom: DeepTopicSource): String? = current(atom)?.text

    /** One atom of each file among [units] whose text has to be read before it can be shown. */
    fun missing(units: List<ReviewSource>): List<DeepTopicSource> =
        units
            .asSequence()
            .filterIsInstance<DeepTopicSource>()
            .distinctBy { it.absolutePath }
            .filter { it.textNeedsMaterialization && current(it) == null }
            .toList()

    /** Reads the text of [atom]'s file. Blocking; call it off the EDT. */
    fun load(atom: DeepTopicSource) {
        loaded[atom.absolutePath] =
            try {
                Loaded(atom.sourceFile, atom.fileText.orEmpty(), true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                Loaded(atom.sourceFile, e.message.orEmpty(), false)
            } catch (e: IOException) {
                Loaded(atom.sourceFile, unreadable(atom), false)
            } catch (e: UncheckedIOException) {
                Loaded(atom.sourceFile, unreadable(atom), false)
            }
    }

    private fun unreadable(atom: DeepTopicSource) = "${atom.filePath} could not be read."

    /** Drops the texts of files no longer among [units]. */
    fun retain(units: List<ReviewSource>) {
        if (loaded.isEmpty()) return
        loaded.keys.retainAll(units.filterIsInstance<DeepTopicSource>().mapTo(hashSetOf()) { it.absolutePath })
    }
}

/** The files of the Document view in scope order, and the rail cards beside their atoms. */
internal class DeepTopicDocument(
    val files: List<DeepTopicDocumentFile>,
    val spans: List<DeepTopicSpan>,
    private val labels: Map<String, String>,
) {
    /** [atomsOf] by level and identity; the document never changes, and hovering asks for the same topics again and again. */
    private val atomsByTopic = HashMap<Pair<Int, String?>, Set<String>>()

    /** Every atom under the topic [identity] at [level], in any file; a null [identity] gives the atoms awaiting a topic. */
    fun atomsOf(
        level: Int,
        identity: String?,
    ): Set<String> = synchronized(atomsByTopic) { atomsByTopic.getOrPut(level to identity) { collectAtoms(level, identity) } }

    private fun collectAtoms(
        level: Int,
        identity: String?,
    ): Set<String> =
        files
            .asSequence()
            .flatMap { it.atoms }
            .filter { atom ->
                val label = labels[atom.path]
                if (identity == null) {
                    label == null
                } else {
                    label != null && topicKey(label, level) == identity
                }
            }.mapTo(hashSetOf()) { it.path }
}

/**
 * Groups the atoms among [units] by file, each file whole and in the order its first atom appears, and builds the rail
 * cards of [depth] levels from [labels]. Atoms without a topic get a placeholder card in the leaf column. Files whose text
 * is not in [texts] are read now.
 */
internal fun deepTopicDocument(
    units: List<ReviewSource>,
    labels: Map<String, String>,
    depth: Int,
    texts: DeepTopicTexts? = null,
): DeepTopicDocument {
    val byFile = units.filterIsInstance<DeepTopicSource>().distinctBy { it.path }.groupBy { it.absolutePath }
    val files =
        byFile.values.map { atoms ->
            val sorted = atoms.sortedWith(compareBy({ it.lines.first }, { it.lines.last }))
            val first = sorted.first()
            DeepTopicDocumentFile(
                first.filePath,
                first.absolutePath,
                texts?.text(first)
                    ?: shownSourceText { first.fileText ?: sorted.joinToString("\n") { it.text.orEmpty() } }.orEmpty(),
                sorted,
            )
        }
    val spans = mutableListOf<DeepTopicSpan>()
    for ((index, file) in files.withIndex()) {
        for (level in 0 until depth) {
            var run = mutableListOf<DeepTopicSource>()
            var runKey: String? = null

            fun close() {
                if (run.isNotEmpty() && runKey != null) {
                    val path = if (runKey == PENDING) null else labels.getValue(run.first().path).split(" > ").take(level + 1)
                    spans += DeepTopicSpan(index, level, path, run)
                }
                run = mutableListOf()
                runKey = null
            }
            for (atom in file.atoms) {
                val label = labels[atom.path]
                val key =
                    when {
                        label == null -> PENDING.takeIf { level == depth - 1 }
                        else -> topicKey(label, level)
                    }
                if (key != runKey) close()
                if (key != null) {
                    run += atom
                    runKey = key
                }
            }
            close()
        }
    }
    return DeepTopicDocument(files, spans, labels)
}

private const val PENDING = "\u0000pending"

/** The first `level + 1` levels of [label], as [dev.insight.review.TopicNode.identity] compares them; null when it has fewer. */
private fun topicKey(
    label: String,
    level: Int,
): String? =
    label
        .split(" > ")
        .takeIf { it.size > level }
        ?.take(level + 1)
        ?.joinToString(" > ")
        ?.lowercase()
