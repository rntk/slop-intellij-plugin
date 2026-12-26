package dev.insight.review.ui

import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.util.base.DiffViewerBase
import com.intellij.diff.tools.util.base.DiffViewerListener
import com.intellij.diff.util.Side
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LineNumberConverter
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import dev.insight.agent.SourceSide
import dev.insight.core.EmbeddedDiffPanel
import dev.insight.model.PatchSource
import dev.insight.model.ReviewFile
import dev.insight.model.ReviewSource
import dev.insight.review.ReviewCodeLocation
import dev.insight.review.constructs.ConstructSide
import dev.insight.review.constructs.ConstructSnippet
import dev.insight.review.constructs.constructSourceText
import dev.insight.review.constructs.extractSnippet
import dev.insight.ui.keepFocusWithin
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

internal enum class ConstructViewMode(
    val label: String,
) {
    DIFF("Diff"),
    FULL_FILE("Full file"),
    SNIPPET("Snippet"),
    ;

    override fun toString(): String = label
}

/** A native diff of one file, which [ConstructSourceViewer] shows and disposes. */
internal interface ConstructDiffView : Disposable {
    val component: JComponent
    val panel: EmbeddedDiffPanel
    val isDisposed: Boolean

    /** The editors showing one side; none when the viewer merges both sides into one document. */
    fun editors(side: Side): List<EditorEx>
}

/**
 * Shows the file of the selected occurrence as a diff, in full or as a snippet, with the occurrence and the others of its
 * file highlighted and the selected one scrolled into view. The editor is kept while the same text stays shown. EDT.
 */
internal class ConstructSourceViewer(
    private val project: Project?,
    /** Takes the focus when the editor that had it is replaced. */
    private val focusFallback: JComponent,
    /** Opens the diff of a file at a zero-based line of one side. */
    private val openDiff: (file: ReviewFile, side: Side, line: Int) -> ConstructDiffView,
) : Disposable {
    private data class ViewerKey(
        val path: String,
        val side: ConstructSide,
        val mode: ConstructViewMode,
        val revision: Int,
        val snippetRange: IntRange?,
    )

    private var activeViewerKey: ViewerKey? = null
    private var activeEditor: EditorEx? = null
    private var activeDiffEditor: ConstructDiffView? = null
    private val activeHighlighters = mutableListOf<RangeHighlighter>()
    private val emptyLabel =
        JBLabel("Select an occurrence on the left to inspect its source.", SwingConstants.CENTER).apply {
            foreground = UIUtil.getContextHelpForeground()
        }

    /** The occurrence last passed to [show]; null once cleared. */
    private var shownItem: ConstructRangeItem? = null

    val component: JPanel =
        JPanel(BorderLayout()).apply {
            name = "constructs-viewer-host"
            add(emptyLabel, BorderLayout.CENTER)
        }

    /** Shows [item] in [source] of the review's [revision]; a diff without both sides falls back to the full file. */
    fun show(
        item: ConstructRangeItem,
        source: ReviewSource?,
        requestedMode: ConstructViewMode,
        revision: Int,
    ) {
        shownItem = item
        val reviewFile = source as? ReviewFile
        keepFocusWithin(component, fallback = focusFallback) {
            when (requestedMode) {
                ConstructViewMode.DIFF ->
                    if (reviewFile == null || reviewFile.before == null || reviewFile.after == null) {
                        showSourceViewer(source, item, revision, snippet = false)
                    } else {
                        showDiffViewer(reviewFile, item, revision)
                    }
                ConstructViewMode.FULL_FILE -> showSourceViewer(source, item, revision, snippet = false)
                ConstructViewMode.SNIPPET -> showSourceViewer(source, item, revision, snippet = true)
            }
        }
    }

    /** Releases the editor and asks for a selection. */
    fun clear() {
        shownItem = null
        keepFocusWithin(component, fallback = focusFallback) {
            releaseViewer()
            component.removeAll()
            component.add(emptyLabel, BorderLayout.CENTER)
        }
        component.revalidate()
        component.repaint()
    }

    override fun dispose() = releaseViewer()

    private fun showSourceViewer(
        source: ReviewSource?,
        item: ConstructRangeItem,
        revision: Int,
        snippet: Boolean,
    ) {
        val rawText = constructSourceText(source, item.range.side)
        if (rawText == null) {
            releaseViewer()
            component.removeAll()
            component.add(
                JBLabel("Source text unavailable for ${item.file.path}", SwingConstants.CENTER).apply {
                    foreground = UIUtil.getContextHelpForeground()
                },
                BorderLayout.CENTER,
            )
            component.revalidate()
            component.repaint()
            return
        }

        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val mode = if (snippet) ConstructViewMode.SNIPPET else ConstructViewMode.FULL_FILE
        val snippetData: ConstructSnippet? =
            if (snippet) {
                extractSnippet(normalized, item.range.startLine, item.range.endLine, SNIPPET_CONTEXT_LINES)
            } else {
                null
            }

        val key =
            ViewerKey(
                path = item.file.path,
                side = item.range.side,
                mode = mode,
                revision = revision,
                snippetRange = snippetData?.let { it.firstLine..it.lastLine },
            )

        val editor =
            if (key == activeViewerKey && activeEditor?.isDisposed == false) {
                activeEditor!!
            } else {
                releaseViewer()
                val shownText = snippetData?.text ?: normalized
                val document = EditorFactory.getInstance().createDocument(shownText)
                val created = EditorFactory.getInstance().createViewer(document, project) as EditorEx
                created.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, item.file.path)
                created.settings.apply {
                    isLineNumbersShown = true
                    isFoldingOutlineShown = false
                    isLineMarkerAreaShown = false
                    isUseSoftWraps = false
                    additionalLinesCount = 0
                    additionalColumnsCount = 0
                }
                if (snippetData != null) {
                    created.gutter.setLineNumberConverter(
                        object : LineNumberConverter {
                            override fun convert(
                                editor: Editor,
                                lineNumber: Int,
                            ): Int = snippetData.firstLine + lineNumber - 1

                            override fun getMaxLineNumber(editor: Editor): Int = snippetData.lastLine
                        },
                    )
                }
                ReviewCodeNavigation.install(created, project) { line, column ->
                    if (line !in 0 until created.document.lineCount) {
                        null
                    } else {
                        val fileLine = (snippetData?.firstLine ?: 1) + line
                        val sourceSide =
                            if (source is PatchSource) {
                                if (item.range.side == ConstructSide.BEFORE) SourceSide.BEFORE else SourceSide.AFTER
                            } else {
                                SourceSide.CURRENT
                            }
                        ReviewCodeLocation(
                            path = item.file.path,
                            text = normalized,
                            line = fileLine,
                            column = column,
                            absolutePath = item.file.absolutePath.takeIf { it.isNotEmpty() },
                            side = sourceSide,
                            reviewFile = source as? ReviewFile,
                        )
                    }
                }
                activeEditor = created
                activeViewerKey = key
                component.removeAll()
                component.add(created.component, BorderLayout.CENTER)
                component.revalidate()
                component.repaint()
                created
            }

        highlightEditorRanges(editor, item, snippetData)
    }

    private fun highlightEditorRanges(
        editor: EditorEx,
        active: ConstructRangeItem,
        snippetData: ConstructSnippet?,
    ) {
        clearHighlighters()
        val document = editor.document
        if (document.lineCount == 0) return

        val firstVisibleLine = snippetData?.firstLine ?: 1
        val fileRanges = active.file.ranges.filter { it.side == active.range.side }
        for (range in fileRanges) {
            val isSelected = range == active.range
            // A passive range enclosing the selected one would tint the whole area around it and hide where it is.
            if (!isSelected && range.startLine <= active.range.startLine && range.endLine >= active.range.endLine) continue
            val startZero = (range.startLine - firstVisibleLine).coerceIn(0, document.lineCount - 1)
            val endZero = (range.endLine - firstVisibleLine).coerceIn(startZero, document.lineCount - 1)
            if (snippetData != null && (range.endLine < snippetData.firstLine || range.startLine > snippetData.lastLine)) {
                continue
            }
            val startOffset = document.getLineStartOffset(startZero)
            val endOffset = document.getLineEndOffset(endZero)
            val layer = if (isSelected) HighlighterLayer.SELECTION - 1 else HighlighterLayer.SELECTION - 2
            val attrs = if (isSelected) activeHighlightAttributes() else passiveHighlightAttributes()
            activeHighlighters +=
                editor.markupModel.addRangeHighlighter(
                    startOffset,
                    endOffset,
                    layer,
                    attrs,
                    HighlighterTargetArea.LINES_IN_RANGE,
                )
        }

        val targetLine = (active.range.startLine - firstVisibleLine).coerceIn(0, document.lineCount - 1)
        editor.caretModel.moveToOffset(document.getLineStartOffset(targetLine))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        // A viewer created for this selection has no size until it is laid out, so the scroll above may not take;
        // repeat it once layout has run.
        SwingUtilities.invokeLater {
            if (editor.isDisposed || activeEditor !== editor || shownItem != active) return@invokeLater
            editor.scrollingModel.disableAnimation()
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            editor.scrollingModel.enableAnimation()
        }
    }

    private fun showDiffViewer(
        file: ReviewFile,
        item: ConstructRangeItem,
        revision: Int,
    ) {
        val diffSide = if (item.range.side == ConstructSide.BEFORE) Side.LEFT else Side.RIGHT
        val key = ViewerKey(item.file.path, item.range.side, ConstructViewMode.DIFF, revision, null)
        val diffEditor =
            if (key == activeViewerKey && activeDiffEditor?.isDisposed == false) {
                activeDiffEditor!!
            } else {
                releaseViewer()
                val created = openDiff(file, diffSide, (item.range.startLine - 1).coerceAtLeast(0))
                activeDiffEditor = created
                activeViewerKey = key
                component.removeAll()
                component.add(created.component, BorderLayout.CENTER)
                component.revalidate()
                component.repaint()

                fun listenForRediff() {
                    val viewer = created.panel.activeViewer as? DiffViewerBase ?: return
                    viewer.addListener(
                        object : DiffViewerListener() {
                            override fun onAfterRediff() {
                                if (created.panel.activeViewer === viewer) showDiffSelection(created)
                            }
                        },
                    )
                }
                created.panel.addViewerChangedListener(created) {
                    listenForRediff()
                    showDiffSelection(created)
                }
                listenForRediff()
                created
            }

        showDiffSelection(diffEditor)
    }

    private fun showDiffSelection(diffEditor: ConstructDiffView) {
        if (activeDiffEditor !== diffEditor || diffEditor.isDisposed) return
        val item = shownItem ?: return
        val viewer = diffEditor.panel.activeViewer ?: return
        if (viewer is DiffViewerBase && viewer.hasPendingRediff()) return
        if (viewer is UnifiedDiffViewer && !viewer.isContentGood) return

        val side = if (item.range.side == ConstructSide.BEFORE) Side.LEFT else Side.RIGHT
        val editors = if (viewer is UnifiedDiffViewer) listOf(viewer.editor) else diffEditor.editors(side)
        clearHighlighters()
        for (editor in editors) {
            val doc = editor.document

            fun toEditorLine(sourceLine: Int): Int? {
                val line = sourceLine - 1
                val mapped = if (viewer is UnifiedDiffViewer) viewer.transferLineToOnesideStrict(side, line) else line
                return mapped.takeIf { it in 0 until doc.lineCount }
            }

            for (range in item.file.ranges.filter { it.side == item.range.side }) {
                val start = toEditorLine(range.startLine) ?: continue
                val end = toEditorLine(range.endLine) ?: start
                val selected = range == item.range
                activeHighlighters +=
                    editor.markupModel.addRangeHighlighter(
                        doc.getLineStartOffset(start),
                        doc.getLineEndOffset(end.coerceAtLeast(start)),
                        if (selected) HighlighterLayer.SELECTION - 1 else HighlighterLayer.SELECTION - 2,
                        if (selected) activeHighlightAttributes() else passiveHighlightAttributes(),
                        HighlighterTargetArea.LINES_IN_RANGE,
                    )
            }
            val targetLine = toEditorLine(item.range.startLine) ?: continue
            val offset = doc.getLineStartOffset(targetLine)
            val folding = editor.foldingModel
            folding.getCollapsedRegionAtOffset(offset)?.let { region ->
                folding.runBatchFoldingOperation { region.isExpanded = true }
            }
            editor.caretModel.moveToOffset(offset)
            editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
        }
    }

    private fun clearHighlighters() {
        for (highlighter in activeHighlighters) {
            if (highlighter.isValid) highlighter.dispose()
        }
        activeHighlighters.clear()
    }

    private fun releaseViewer() {
        clearHighlighters()
        activeViewerKey = null
        activeEditor?.let { editor ->
            activeEditor = null
            if (!editor.isDisposed) EditorFactory.getInstance().releaseEditor(editor)
        }
        activeDiffEditor?.let { diffEditor ->
            activeDiffEditor = null
            Disposer.dispose(diffEditor)
        }
    }

    private companion object {
        const val SNIPPET_CONTEXT_LINES = 5

        val PASSIVE_BG = JBColor(Color(0xFF, 0xF3, 0xC4, 140), Color(0x4E, 0x43, 0x24, 160))
        val ACTIVE_BG = JBColor(Color(0xFF, 0xD5, 0x4F, 190), Color(0x6B, 0x54, 0x1E, 210))

        fun passiveHighlightAttributes(): TextAttributes =
            EditorColorsManager.getInstance().globalScheme.getAttributes(EditorColors.SEARCH_RESULT_ATTRIBUTES)
                ?: TextAttributes().apply { backgroundColor = PASSIVE_BG }

        fun activeHighlightAttributes(): TextAttributes =
            EditorColorsManager.getInstance().globalScheme.getAttributes(EditorColors.TEXT_SEARCH_RESULT_ATTRIBUTES)
                ?: TextAttributes().apply { backgroundColor = ACTIVE_BG }
    }
}
