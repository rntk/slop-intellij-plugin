package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.ReviewVocabulary
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingUtilities

/** File navigation and generation commands supplied by the canvas hosting the file view. */
internal data class FileViewCanvasActions(
    val openFileAt: (String, Int?) -> Unit,
    val showFileLines: (String, IntRange) -> Unit,
    val close: () -> Unit,
    val summarize: () -> Unit,
    val generateTopics: () -> Unit,
)

/** Builds the file view and retains its reading position while that file's analysis changes. */
internal class FileViewCanvasCard(
    private val vocabulary: ReviewVocabulary,
    private val actions: FileViewCanvasActions,
    private val project: Project? = null,
) {
    private var filePath: String? = null

    /** Where the camera is, kept while the same file's analysis, topics or summaries change. */
    private val camera = CameraMemory()

    fun update(content: FileViewCard?) {
        val path = content?.file?.path
        if (path != filePath) camera.clear()
        filePath = path
    }

    /**
     * One file block by block, each beside the topics and summaries of the files its calls end in; selection and new
     * topics or summaries rebuild only this card, in place.
     */
    fun card(content: FileViewCard): JPanel {
        update(content)
        val structure = content.structure
        val width = DocumentColumnsPanel.defaultWidth(FileStructurePanel.railDepth(content))
        val panel =
            structure?.let {
                FileStructurePanel(
                    content,
                    it,
                    FileStructureActions(openFile = actions.openFileAt, showLines = actions.showFileLines),
                    vocabulary,
                    project,
                    camera,
                )
            }
        val controls = panel?.controls()
        val header =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(8, 12, 8, 8))
                add(
                    JLabel(
                        listOfNotNull(
                            "File view · ${content.file.path}",
                            structure?.let {
                                "${it.blocks.size} ${if (it.blocks.size == 1) "block" else "blocks"} · reaches ${files(
                                    content.reached().size,
                                )}"
                            },
                        ).joinToString(" · "),
                    ).apply {
                        font = scaledFont(JBFont.small())
                        foreground = UIUtil.getContextHelpForeground()
                        toolTipText =
                            "Blocks, calls and reached files come from resolving the source: each call is followed " +
                            "through the call graph " +
                            "to the next project file, following local helpers. Hover a source line or topic " +
                            "card for its neighbors' summaries. " +
                            "Calls are static, not runtime order. Topics and summaries are the assistant's interpretation."
                    },
                    BorderLayout.CENTER,
                )
                add(
                    JPanel(FlowLayout(FlowLayout.LEFT, scaled(4), 0)).apply {
                        isOpaque = false
                        controls?.let(::add)
                        if (content.missingTopics > 0) {
                            add(
                                JButton("Classify").apply {
                                    font = scaledFont(JBFont.small())
                                    cursor = Cursor.getDefaultCursor()
                                    isEnabled = content.canRun
                                    toolTipText = "${files(content.missingTopics)} reached from this file have no topic yet (/topics)"
                                    addActionListener { actions.generateTopics() }
                                },
                            )
                        }
                        if (content.missingSummaries > 0) {
                            add(
                                JButton("Summarize").apply {
                                    font = scaledFont(JBFont.small())
                                    cursor = Cursor.getDefaultCursor()
                                    isEnabled = content.canRun
                                    toolTipText =
                                        "${files(content.missingSummaries)} reached from this file have no summary yet (/summaries)"
                                    addActionListener { actions.summarize() }
                                },
                            )
                        }
                        add(
                            InplaceButton(
                                IconButton("Close file view", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                            ) { actions.close() }
                                .apply { cursor = Cursor.getDefaultCursor() },
                        )
                    },
                    BorderLayout.WEST,
                )
            }
        val status =
            when {
                content.error != null -> content.error
                structure == null -> "Following the calls of ${content.file.path}…"
                structure.truncated -> "Some local helper chains reached the analysis limit; neighboring calls may be incomplete."
                else -> null
            }?.let {
                JLabel(it).apply {
                    name = "file-view-status"
                    font = scaledFont(JBFont.small())
                    foreground = UIUtil.getContextHelpForeground()
                    border = JBUI.Borders.empty(8, PADDING, 0, PADDING)
                }
            }
        val card =
            JPanel(BorderLayout()).apply {
                background = UIUtil.getListBackground()
                border = cardBorder()
            }
        card.add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(header, BorderLayout.NORTH)
                status?.let { add(it, BorderLayout.SOUTH) }
            },
            BorderLayout.NORTH,
        )
        if (panel != null) {
            card.putClientProperty(FILLS_VIEWPORT, true)
            card.add(cameraReadingArea(panel, panel.preferredDocumentSize(), scaled(MAX_BODY_HEIGHT)), BorderLayout.CENTER)
        } else {
            card.preferredSize = Dimension(width, card.preferredSize.height)
        }
        return card
    }

    private fun cardBorder() = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1))

    private fun files(count: Int) = if (count == 1) "1 file" else "$count files"

    private fun scaled(value: Int) = zoomScaled(value, 1.0)

    private fun scaledFont(font: java.awt.Font) = font.zoomed(1.0)

    private companion object {
        const val PADDING = 12
        const val MAX_BODY_HEIGHT = 900
    }
}
