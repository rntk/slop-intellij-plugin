package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.context.installContextKeys
import dev.insight.context.prepareContextPicker
import dev.insight.review.ReportTargetKind
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSummaries
import dev.insight.review.ReviewTopics
import dev.insight.review.ReviewVocabulary
import dev.insight.ui.pixelBorder
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.border.MatteBorder

/**
 * A run of lines of the viewed file: an outermost function or property, or the lines between them. [reaches] lists the
 * neighboring project files reached by the block's calls; paths in the review's scope are scope paths, others project-relative.
 * [lineReaches] keeps those neighbors per call line. [title] names the declaration, null for the lines between.
 */
internal data class FileBlock(
    val lines: IntRange,
    val title: String?,
    val reaches: List<String>,
    val lineReaches: Map<Int, List<String>> = emptyMap(),
)

/** The structure of one file at [fingerprint]: its blocks top to bottom and neighboring calls per line. */
internal data class FileStructure(
    val path: String,
    val fingerprint: String,
    val blocks: List<FileBlock>,
    /** True when local helper traversal was cut at the depth or visit limit. */
    val truncated: Boolean = false,
)

/**
 * What the canvas shows in File view: [file] block by block, each with the topics and summaries of the code it reaches.
 * [structure] is null while it is analyzed, or with [error] when it could not be. [canRun] allows topic and summary runs.
 */
internal data class FileViewCard(
    val file: ReviewSource,
    val structure: FileStructure?,
    val error: String?,
    val topics: ReviewTopics,
    val summaries: ReviewSummaries,
    val canRun: Boolean,
) {
    /** The scope's files reached by any block, without a topic or a summary yet. */
    val missingTopics: Int get() = reached().count { it in scopePaths && it !in topics.labels }
    val missingSummaries: Int get() = reached().count { it in scopePaths && fileSummaries[it] == null }

    val scopePaths: Set<String> by lazy {
        topics.files.mapTo(
            hashSetOf(),
        ) { it.path } +
            summaries.tree.nodes
                .firstOrNull()
                ?.files
                .orEmpty()
    }
    val fileSummaries get() = summaries.fileTexts

    fun reached(): Set<String> = structure?.blocks.orEmpty().flatMapTo(linkedSetOf()) { it.reaches }
}

internal class FileStructureActions(
    val openFile: (path: String, line: Int?) -> Unit,
    val showLines: (path: String, lines: IntRange) -> Unit,
)

/**
 * One file read as a document of its blocks, with neighboring files' topics on the right rail. Summaries appear in the left
 * margin only while hovering a topic card or the corresponding source line.
 */
internal class FileStructurePanel(
    private val card: FileViewCard,
    private val structure: FileStructure,
    private val actions: FileStructureActions,
    vocabulary: ReviewVocabulary = ReviewVocabulary.CODE,
    project: Project? = null,
    memory: CameraMemory = CameraMemory(),
) : DocumentColumnsPanel(vocabulary, project, memory) {
    /** A block as a document section; its path is unique within the document. */
    private class BlockSource(
        val index: Int,
        val block: FileBlock,
        val file: ReviewSource,
        private val lineStarts: IntArray,
    ) : ReviewSource {
        override val path: String = "${file.path}#L${block.lines.first}-${block.lines.last}"
        override val absolutePath: String get() = file.absolutePath
        override val fingerprint: String get() = file.fingerprint
        override val facts: List<String> get() = listOf("Lines ${block.lines.first}–${block.lines.last}")

        /** Lines `[from, to)` of the file, zero-based and clamped like `split('\n').subList`. */
        private val from = (block.lines.first - 1).coerceIn(0, lineStarts.size)
        private val to = block.lines.last.coerceIn(0, lineStarts.size)

        override val lineCount: Int get() = maxOf(1, to - from)

        /** Sliced from the file on each read, so the file text keeps a single owner ([file]). */
        override val text: String
            get() = sliceFileLines(file.text.orEmpty(), lineStarts, from, to)
    }

    /** Start offset of each `\n`-separated line; a few bytes per line instead of a per-line `String` copy. */
    private val lineStarts = fileLineStarts(card.file.text.orEmpty())
    private val digits = lineStarts.size.toString().length
    private val sourceViews = mutableMapOf<Int, SourceTextView>()
    private val summaryPaths = mutableMapOf<String, List<String>>()
    private val summaryLines = mutableMapOf<String, Set<Int>>()
    private val lineItems = mutableMapOf<Int, RailItem>()
    private val topicItems = mutableListOf<RailItem>()

    init {
        val sources =
            structure.blocks.mapIndexed { index, block ->
                BlockSource(
                    index,
                    block,
                    card.file,
                    lineStarts,
                )
            }
        val depth = railDepth(card)
        structure.blocks.forEachIndexed { index, block ->
            val groups = groups(card, block)
            groups.entries.forEachIndexed { lane, (topic, paths) ->
                val key = "$index:$topic"
                summaryPaths[key] = paths
                summaryLines[key] = block.lineReaches.filterValues { reached -> reached.any { it in paths } }.keys
                topicItems +=
                    RailItem(
                        key = key,
                        name = "reached-topic:$index:$topic",
                        title = topicTitle(topic),
                        family = topic.takeUnless { it == PENDING || it == OUTSIDE }?.substringBefore(" > "),
                        level = depth - 1 - lane,
                        first = index,
                        last = index,
                        tooltip = "${topicTitle(topic)} · ${paths.joinToString(", ")} · hover for summaries",
                        summary = paths.mapNotNull { card.fileSummaries[it] }.joinToString("\n"),
                    )
            }
            for ((line, paths) in block.lineReaches) {
                val key = "line:$line"
                summaryPaths[key] = paths
                summaryLines[key] = setOf(line)
                lineItems[line] = RailItem(key, key, "Line $line", null, 0, index, index, "Line $line")
            }
        }
        // The margin is sized for the longest word of what it shows: the reached files' summaries.
        val margins =
            sources.associate { source ->
                source.path to
                    source.block.reaches
                        .mapNotNull { card.fileSummaries[it] }
                        .joinToString(" ")
                        .ifEmpty { null }
            }
        layoutDocument(sources, margins, topicItems, depth, missingSummary = "")
    }

    override fun countLabel(count: Int) = pluralCount(count, "block")

    override fun headerTitle(file: ReviewSource): String {
        val block = (file as BlockSource).block
        return block.title ?: "Lines ${block.lines.first}–${block.lines.last}"
    }

    override fun headerDetails(file: ReviewSource): String {
        val block = (file as BlockSource).block
        val reach =
            when (block.reaches.size) {
                0 -> "no neighboring calls"
                1 -> "calls 1 neighboring file"
                else -> "calls ${block.reaches.size} neighboring files"
            }
        return listOfNotNull("Lines ${block.lines.first}–${block.lines.last}".takeIf { block.title != null }, reach).joinToString(" · ")
    }

    override fun headerIcon(file: ReviewSource): Icon? = null

    override fun sectionBody(file: ReviewSource): SourceTextView {
        val source = file as BlockSource
        val index = source.index
        return SourceTextView(source.text, 0, 1.0, source.block.lines.first, digits) { line ->
            val paths = line?.let { source.block.lineReaches[it] }.orEmpty()
            hoverSource(
                lineItems[line],
                topicItems
                    .filter { item ->
                        item.first == index && summaryPaths[item.key].orEmpty().any { it in paths }
                    }.mapTo(hashSetOf()) { it.key },
            )
        }.also {
            it.enableNavigation(project, card.file)
            sourceViews[index] = it
        }
    }

    /** No persistent notes: a hover overlays only the relevant neighboring summaries. */
    override fun hasFileNote(file: ReviewSource): Boolean = false

    override fun cardNote(
        item: RailItem,
        width: Int,
    ): JComponent =
        JPanel(VerticalLayout(cardScaled(6))).apply {
            background = UIUtil.getListBackground()
            border = pixelBorder(cardScaled(4), cardScaled(NOTE_INSET), cardScaled(4), cardScaled(2))
            val inner = width - cardScaled(NOTE_INSET) - cardScaled(2)
            for ((topic, paths) in summaryPaths[item.key].orEmpty().groupBy { topic(card, it) }) {
                add(topicSummary(topic, paths, inner))
            }
            preferredSize = Dimension(width, preferredSize.height)
        }

    override fun activeChanged(item: RailItem?) {
        val activeLines = item?.let { summaryLines[it.key] }.orEmpty()
        sourceViews.forEach { (index, view) ->
            view.highlightedLines = activeLines.filterTo(hashSetOf()) { it in structure.blocks[index].lines }
        }
    }

    /** Context… for a neighboring file's link: by right click, the menu key or the Context picker's shortcut. */
    private fun installNeighborContext(
        link: ActionLink,
        path: String,
    ) {
        val project = project ?: return
        val pick = {
            captureReportLinkContextPick(
                project,
                ReportTargetKind.FILE,
                path,
                null,
                emptyList(),
                null,
                emptyMap(),
                null,
                null,
                null,
            )()
        }
        link.installTitleMenu {
            JPopupMenu().also { addReviewContextItem(it, project, prepare = pick) }
        }
        installContextKeys(
            link,
            showMenu = { at -> link.componentPopupMenu?.show(at.component, at.point.x, at.point.y) },
            showPicker = { at -> prepareContextPicker(project, link, at, pick) },
        )
    }

    private fun topicSummary(
        topic: String,
        paths: List<String>,
        width: Int,
    ): JComponent =
        JPanel(VerticalLayout(cardScaled(4))).apply {
            val labeled = topic != PENDING && topic != OUTSIDE
            name = "neighbor-summary:$topic"
            isOpaque = true
            background = UIUtil.getListBackground()
            border =
                JBUI.Borders.compound(
                    MatteBorder(1, 1, 1, 1, JBColor.border()),
                    MatteBorder(0, cardScaled(RAIL_ACCENT), 0, 0, if (labeled) accent(topic.substringBefore(" > ")) else JBColor.border()),
                    pixelBorder(cardScaled(4), cardScaled(6), cardScaled(4), cardScaled(4)),
                )
            val inner = width - cardScaled(RAIL_ACCENT) - cardScaled(10) - 2
            add(
                text(
                    topicTitle(topic),
                    inner,
                    if (labeled) cardFont(JBFont.label().asBold()) else cardFont(JBFont.label()).deriveFont(Font.ITALIC),
                    if (labeled) null else help,
                ),
            )
            for (path in paths) {
                val name = path.substringAfterLast('/')
                add(
                    JPanel(BorderLayout(cardScaled(4), 0)).apply {
                        isOpaque = false
                        add(
                            JLabel(FileTypeManager.getInstance().getFileTypeByFileName(name).icon ?: AllIcons.FileTypes.Any_type),
                            BorderLayout.WEST,
                        )
                        add(
                            ActionLink(name) { actions.openFile(path, null) }.apply {
                                font = cardFont(JBFont.small())
                                toolTipText = path
                                minimumSize = Dimension(0, preferredSize.height)
                                installNeighborContext(this, path)
                            },
                            BorderLayout.CENTER,
                        )
                    },
                )
                if (topic == OUTSIDE) continue
                val summary = card.fileSummaries[path]
                add(
                    if (summary != null) {
                        text(summary, inner, cardFont(JBFont.label()), null)
                    } else {
                        text("No summary yet", inner, cardFont(JBFont.small()).deriveFont(Font.ITALIC), help)
                    },
                )
            }
            toolTipText = if (labeled) "$topic · LLM interpretation of the neighboring files" else null
        }

    /** Context… for the block a header, margin note or rail card belongs to, selecting its lines in the file. */
    override fun installEntryMenu(
        component: JComponent,
        target: EntryTarget,
    ) {
        val project = project
        val lines =
            when (target) {
                is EntryTarget.OfFile -> (target.file as? BlockSource)?.block?.lines
                is EntryTarget.OfPart -> (target.part.file as? BlockSource)?.block?.lines
                is EntryTarget.OfItem -> structure.blocks.getOrNull(target.item.first)?.lines
            }
        component.installTitleMenu(sourceContextMenu(project, card.file, lines))
    }

    override fun openFile(file: ReviewSource) = actions.openFile(card.file.path, (file as? BlockSource)?.block?.lines?.first)

    override fun showFileAction(file: ReviewSource): (() -> Unit)? =
        (file as? BlockSource)?.let { source -> { actions.showLines(card.file.path, source.block.lines) } }

    override fun isSelected(item: RailItem): Boolean = false

    override fun select(item: RailItem) {}

    companion object {
        private const val PENDING = "\u0000pending"
        private const val OUTSIDE = "\u0000outside"

        private fun topic(
            card: FileViewCard,
            path: String,
        ) = card.topics.labels[path] ?: if (path in card.scopePaths) PENDING else OUTSIDE

        private fun topicTitle(topic: String) =
            when (topic) {
                PENDING -> "Awaiting topic"
                OUTSIDE -> "Outside the review scope"
                else -> topic
            }

        private fun groups(
            card: FileViewCard,
            block: FileBlock,
        ) = block.reaches.groupBy { topic(card, it) }

        fun railDepth(card: FileViewCard) = card.structure?.blocks?.maxOfOrNull { groups(card, it).size } ?: 0
    }
}

/** Start offset of every line of `text.split('\n')`, so an empty or newline-terminated text counts its final empty line. */
internal fun fileLineStarts(text: String): IntArray {
    var count = 1
    for (c in text) if (c == '\n') count++
    val starts = IntArray(count)
    var line = 1
    for (i in text.indices) if (text[i] == '\n') starts[line++] = i + 1
    return starts
}

/**
 * Lines `[from, to)` of [text] (indices into [lineStarts]), each followed by `\n`; equal to
 * `text.split('\n').subList(from, to).joinToString("\n") + "\n"` without splitting the whole file.
 */
internal fun sliceFileLines(
    text: String,
    lineStarts: IntArray,
    from: Int,
    to: Int,
): String {
    if (from >= to || from >= lineStarts.size) return "\n"
    val start = lineStarts[from].coerceAtMost(text.length)
    val end = (if (to < lineStarts.size) lineStarts[to] - 1 else text.length).coerceIn(start, text.length)
    return text.substring(start, end) + "\n"
}
