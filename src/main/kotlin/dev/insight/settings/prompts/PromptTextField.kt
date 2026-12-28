package dev.insight.settings.prompts

import com.intellij.openapi.Disposable
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorModificationUtilEx
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.SoftWrapChangeListener
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.EditorTextField
import com.intellij.util.ui.JBUI
import dev.insight.prompts.PromptTemplates
import java.awt.Dimension
import javax.swing.SwingUtilities

/**
 * A plain text editor with soft wraps that grows with its text and then scrolls. It colors the placeholders in
 * [variables], and others as errors; with null, placeholders mean nothing. The editor is released with [parent].
 */
internal class PromptTextField(
    text: String,
    private val variables: Set<String>?,
    parent: Disposable,
) : EditorTextField(EditorFactory.getInstance().createDocument(text), currentProject(), PlainTextFileType.INSTANCE, false, false) {
    init {
        setFontInheritedFromLAF(false)
        setDisposedWith(parent)
    }

    override fun createEditor(): EditorEx =
        super.createEditor().apply {
            settings.isUseSoftWraps = true
            settings.isPaintSoftWraps = false
            settings.additionalLinesCount = 0
            setVerticalScrollbarVisible(true)
            contentComponent.border = JBUI.Borders.empty(PADDING, PADDING + 2)
            // Tab moves on to the next control, as in other dialogs.
            setEmbeddedIntoDialogWrapper(true)
            softWrapModel.addSoftWrapChangeListener(
                object : SoftWrapChangeListener {
                    override fun softWrapsChanged() = Unit

                    override fun recalculationEnds() = updateHeight()
                },
            )
            highlightPlaceholders(this)
        }

    override fun onEditorAdded(editor: Editor) {
        super.onEditorAdded(editor)
        // Text fields start with the caret at the end, which would show the end of a long text.
        editor.caretModel.moveToOffset(0)
        editor.scrollingModel.scrollToCaret(ScrollType.RELATIVE)
    }

    override fun documentChanged(event: DocumentEvent) {
        super.documentChanged(event)
        getEditor(false)?.let(::highlightPlaceholders)
        updateHeight()
    }

    /** Replaces the selection, or inserts at the caret. */
    fun insert(text: String) {
        val editor = getEditor(true) ?: return
        WriteCommandAction.runWriteCommandAction(project) { EditorModificationUtilEx.insertStringAtCaret(editor, text) }
        requestFocusInWindow()
    }

    private fun highlightPlaceholders(editor: EditorEx) {
        variables ?: return
        // The markup model of this editor holds nothing else.
        editor.markupModel.removeAllHighlighters()
        for ((range, name) in PromptTemplates.placeholderRanges(document.text)) {
            editor.markupModel.addRangeHighlighter(
                if (name in variables) DefaultLanguageHighlighterColors.METADATA else CodeInsightColors.WRONG_REFERENCES_ATTRIBUTES,
                range.first,
                range.last + 1,
                HighlighterLayer.ADDITIONAL_SYNTAX,
                HighlighterTargetArea.EXACT_RANGE,
            )
        }
    }

    /** Later, because soft wraps are often computed during a layout, which would ignore the request. */
    private fun updateHeight() =
        SwingUtilities.invokeLater {
            if (height != preferredSize.height) revalidate()
        }

    override fun getPreferredSize(): Dimension {
        // The field creates its editor lazily, and only when something asks for it.
        val editor = getEditor(isDisplayable)
        val lines = editor?.let { it.offsetToVisualPosition(document.textLength).line + 1 } ?: document.lineCount
        val lineHeight = editor?.lineHeight ?: getFontMetrics(font).height
        return Dimension(JBUI.scale(MIN_WIDTH), lineHeight * lines.coerceIn(MIN_LINES, MAX_LINES) + JBUI.scale(2 * PADDING + BORDER))
    }

    override fun getMinimumSize(): Dimension = preferredSize

    private companion object {
        /** Undo only finds edits made for the project of the window the settings belong to. */
        fun currentProject(): Project =
            IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project ?: ProjectManager.getInstance().openProjects.singleOrNull()
                ?: ProjectManager.getInstance().defaultProject

        const val MIN_LINES = 2
        const val MAX_LINES = 14
        const val MIN_WIDTH = 160
        const val PADDING = 4
        const val BORDER = 6
    }
}
