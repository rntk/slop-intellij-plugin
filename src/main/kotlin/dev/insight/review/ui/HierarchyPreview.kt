package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.diff.DiffFileEditor
import dev.insight.diff.ReviewFile
import dev.insight.review.ReviewSource
import dev.insight.review.ReviewSourceBlock
import dev.insight.review.ReviewSourceRange
import dev.insight.review.linesBetween
import dev.insight.review.splitLineCount
import dev.insight.ui.FirstSizeSplitter
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Keeps evidence beside the chart or directory list, with an independent reading position and one viewer per file. */
internal class HierarchyPreviewPanel(
    left: JComponent,
    private val project: Project?,
    private val emptyText: String = "Hover or click a topic or summary to preview its files.",
    private val remember: (List<String>) -> Unit = {},
    private val createViewer: ((ReviewSource) -> JComponent)? = null,
    detail: JComponent? = null,
    /** A divider position to restore, and where to report the reader's later moves. */
    dividerLocation: Int? = null,
    rememberDivider: (Int) -> Unit = {},
    /** The review's callbacks a title's Context picker carries into other views; without them it still offers the file's own scopes. */
    private val contextHost: AtomsContextHost? = null,
) : JPanel(BorderLayout()),
    Disposable {
    private val blocks =
        JPanel(VerticalLayout(JBUI.scale(8))).apply {
            name = "hierarchy-preview-blocks"
            isOpaque = false
            border = JBUI.Borders.empty(8)
        }

    /** One viewer per file [showFiles] shows; a narrower or overlapping scope keeps the viewers it shares. */
    private val viewers = ViewerLru<ReviewSource, JComponent>(keepIdle = 0)

    /** The viewer [showLines] created. */
    private val lineEditors = mutableListOf<Disposable>()
    private var paths: List<String>? = null
    private var disposed = false

    /** The scope the pointer rests on, shown once it stays there for [HOVER_DELAY_MS]. */
    private var pendingHover: List<ReviewSource>? = null
    private val hoverTimer =
        Timer(HOVER_DELAY_MS) {
            pendingHover?.let(::showFiles)
        }.apply { isRepeats = false }

    constructor(
        chart: HierarchyColumnsPanel,
        left: JComponent,
        project: Project?,
        initialPaths: List<String> = emptyList(),
        remember: (List<String>) -> Unit = {},
        createViewer: ((ReviewSource) -> JComponent)? = null,
        contextHost: AtomsContextHost? = null,
    ) : this(left, project, remember = remember, createViewer = createViewer, contextHost = contextHost) {
        for ((component, files) in chart.previewScopes) {
            val listener =
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) = hoverFiles(files)

                    override fun mouseExited(e: MouseEvent) {
                        val point = SwingUtilities.convertPoint(e.component, e.point, component)
                        if (!component.visibleRect.contains(point)) cancelHover(files)
                    }

                    override fun mousePressed(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e)) showFiles(files)
                    }

                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e)) showFiles(files)
                    }
                }

            fun attach(child: Component) {
                val existing = child.mouseListeners
                existing.forEach(child::removeMouseListener)
                child.addMouseListener(listener)
                existing.forEach(child::addMouseListener)
                if (child is Container) child.components.forEach(::attach)
            }
            attach(component)
            component.addFocusListener(
                object : FocusAdapter() {
                    override fun focusGained(e: FocusEvent) = showFiles(files)
                },
            )
        }
        val sources =
            chart.previewScopes.values
                .flatten()
                .associateBy { it.path }
        showFiles(initialPaths.mapNotNull(sources::get))
    }

    init {
        name = "hierarchy-with-preview"
        val right =
            detail ?: JBScrollPane(blocks).apply {
                name = "hierarchy-preview-scroll"
                verticalScrollBar.unitIncrement = JBUI.scale(16)
            }
        right.preferredSize = Dimension(JBUI.scale(640), left.preferredSize.height)
        left.minimumSize = Dimension(JBUI.scale(240), 0)
        right.minimumSize = Dimension(JBUI.scale(240), 0)
        // Without a saved position the chart starts at its preferred width; resizing keeps the proportion.
        add(
            FirstSizeSplitter(
                left,
                right,
                initialFirstSize = dividerLocation ?: left.preferredSize.width,
                keepFirstSize = false,
                onFirstSizeChanged = { if (it >= 0) rememberDivider(it) },
            ).apply {
                name = "hierarchy-preview-split"
                border = null
                preferredSize = Dimension(left.preferredSize.width + JBUI.scale(640), left.preferredSize.height)
            },
        )
    }

    /** Shows [files] once the pointer rests on them, so sweeping across the chart doesn't build editors on the way. */
    private fun hoverFiles(files: List<ReviewSource>) {
        if (disposed) return
        if (paths == files.distinctBy { it.path }.map { it.path }) {
            pendingHover = null
            hoverTimer.stop()
            return
        }
        if (pendingHover === files && hoverTimer.isRunning) return
        pendingHover = files
        hoverTimer.restart()
    }

    private fun cancelHover(files: List<ReviewSource>) {
        if (pendingHover === files) {
            pendingHover = null
            hoverTimer.stop()
        }
    }

    /** Shows a pending hover now; tests use it in place of waiting. */
    internal fun flushHover() {
        if (hoverTimer.isRunning) pendingHover?.let(::showFiles)
    }

    internal fun showFiles(files: List<ReviewSource>) {
        hoverTimer.stop()
        pendingHover = null
        if (disposed) return
        val unique = files.distinctBy { it.path }
        val next = unique.map { it.path }
        if (paths == next) return
        paths = next
        remember(next)
        releaseLineEditors()
        blocks.removeAll()
        if (unique.isEmpty()) blocks.add(JLabel(emptyText))
        val shown = unique.take(MAX_FILES)
        for (file in shown) {
            val viewer = viewers.getOrCreate(file) { viewer(file) }
            blocks.add(
                JPanel(BorderLayout()).apply {
                    name = "hierarchy-preview:${file.path}"
                    border =
                        JBUI.Borders.customLine(
                            com.intellij.ui.JBColor
                                .border(),
                        )
                    add(
                        JLabel(file.path).apply {
                            border = JBUI.Borders.empty(6)
                            toolTipText = file.path
                            installTitleMenu(sourceContextMenu(project, file, host = contextHost))
                        },
                        BorderLayout.NORTH,
                    )
                    add(viewer, BorderLayout.CENTER)
                },
            )
        }
        viewers.trim(shown.toSet())
        val hidden = unique.size - shown.size
        if (hidden > 0) {
            blocks.add(
                JLabel("+ $hidden more ${if (hidden == 1) "file" else "files"} · choose a narrower item to see them").apply {
                    name = "hierarchy-preview-more"
                    foreground = UIUtil.getContextHelpForeground()
                    border = JBUI.Borders.empty(2, 4)
                },
            )
        }
        blocks.revalidate()
        blocks.repaint()
    }

    private fun viewer(file: ReviewSource): JComponent =
        createViewer?.invoke(file) ?: if (file is ReviewFile) {
            DiffFileEditor(file, project).apply { resizeFor(JBUI.scale(600), 1.0) }
        } else {
            val text = file.text.orEmpty()
            DiffSourceEditor(
                ReviewSourceBlock(
                    ReviewSourceRange(file.path, 1, splitLineCount(text), SourceSide.CURRENT),
                    text,
                    fullText =
                        dev.insight.review.SourceFullText
                            .of(text),
                    absolutePath = file.absolutePath,
                ),
                project,
            ).apply { resizeFor(JBUI.scale(600), 1.0) }
        }

    /** Shows only [lines] (1-based, inclusive) of [file], titled by [title], such as one declaration. */
    internal fun showLines(
        file: ReviewSource,
        lines: IntRange,
        title: String,
    ) {
        hoverTimer.stop()
        pendingHover = null
        if (disposed) return
        val key = listOf("${file.path}:${lines.first}-${lines.last}")
        if (paths == key) return
        paths = key
        remember(listOf(file.path))
        viewers.clear()
        releaseLineEditors()
        blocks.removeAll()
        val text = file.text.orEmpty()
        val total = splitLineCount(text)
        val first = lines.first.coerceIn(1, total)
        val last = lines.last.coerceIn(first, total)
        val shown = linesBetween(text, first, last).joinToString("\n")
        val viewer =
            DiffSourceEditor(
                ReviewSourceBlock(
                    ReviewSourceRange(file.path, first, last, SourceSide.CURRENT),
                    shown,
                    fullText =
                        dev.insight.review.SourceFullText
                            .of(text),
                    absolutePath = file.absolutePath,
                ),
                project,
            ).apply { resizeFor(JBUI.scale(600), 1.0) }
        lineEditors += viewer
        blocks.add(
            JPanel(BorderLayout()).apply {
                name = "hierarchy-preview:${file.path}:$first"
                border =
                    JBUI.Borders.customLine(
                        com.intellij.ui.JBColor
                            .border(),
                    )
                add(
                    JLabel("$title · ${file.path}:$first–$last").apply {
                        border = JBUI.Borders.empty(6)
                        toolTipText = file.path
                        installTitleMenu(sourceContextMenu(project, file, first..last, contextHost))
                    },
                    BorderLayout.NORTH,
                )
                add(viewer, BorderLayout.CENTER)
            },
        )
        blocks.revalidate()
        blocks.repaint()
    }

    private fun releaseLineEditors() {
        lineEditors.forEach(Disposer::dispose)
        lineEditors.clear()
    }

    override fun dispose() {
        disposed = true
        hoverTimer.stop()
        pendingHover = null
        viewers.clear()
        releaseLineEditors()
    }

    companion object {
        /** How long the pointer rests on a topic or summary before its files load. */
        const val HOVER_DELAY_MS = 170

        /** How many files one scope shows; broader scopes list the rest as a count. */
        const val MAX_FILES = 8
    }
}

internal fun findHierarchyPanel(component: Component): HierarchyColumnsPanel? =
    component as? HierarchyColumnsPanel ?: (component as? Container)?.components?.firstNotNullOfOrNull(::findHierarchyPanel)
