package dev.insight.review.ui

import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.PatchSource
import dev.insight.review.RadarSeries
import dev.insight.review.ReviewSource
import dev.insight.review.patchLineCounts
import dev.insight.review.sourceLineCount
import dev.insight.ui.pixelBorder
import dev.insight.ui.zoomScaled
import dev.insight.ui.zoomed
import java.awt.Color
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities

internal val sourcePreviewHeaderColor = JBColor(Color(0xF3F5F8), Color(0x2B2D30))

/** Compact header over a source preview inside a stack of files. */
internal class SourceFileTitleBar(
    path: String,
    title: String,
    facts: List<JLabel>,
    scale: Double = 1.0,
    open: ((String) -> Unit)?,
    /** Builds the menu a right click on the title opens, such as the file's Context picker; null leaves the title without one. */
    titleMenu: (() -> JPopupMenu?)? = null,
) : JPanel(FlowLayout(FlowLayout.LEFT, zoomScaled(6, scale), 0)) {
    init {
        isOpaque = true
        background = sourcePreviewHeaderColor
        border =
            JBUI.Borders.compound(
                JBUI.Borders.customLineBottom(JBColor.border()),
                pixelBorder(zoomScaled(3, scale), zoomScaled(4, scale), zoomScaled(3, scale), zoomScaled(4, scale)),
            )
        add(
            JLabel(title).apply {
                icon = sourceFileIcon(path.substringAfterLast('/'))
                font = JBFont.small().asBold().zoomed(scale)
                showSourcePath(path, open)
            },
        )
        facts.forEach(::add)
        installTitleMenu(titleMenu)
    }
}

internal fun sourceFileIcon(name: String) = runCatching { FileTypeManager.getInstance().getFileTypeByFileName(name).icon }.getOrNull()

internal fun JLabel.showSourcePath(
    path: String,
    open: ((String) -> Unit)?,
) {
    toolTipText = path
    if (open == null) return
    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    toolTipText = "$path · Double-click to open"
    addMouseListener(
        object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) open(path)
            }
        },
    )
}

/** Added and removed lines of a patch, or a snapshot's line count. */
internal fun sourceFileCountFacts(
    file: ReviewSource,
    scale: Double = 1.0,
    indexes: AtomSourceIndexCache? = null,
): List<JLabel> {
    if (file is PatchSource) {
        val (added, removed) =
            indexes?.cachedPatchIndex(file)?.let { it.addedLines to it.removedLines } ?: patchLineCounts(file.patch)
        return listOf(
            diffCountLabel("+$added", RadarSeries.ADDED, scale),
            diffCountLabel("−$removed", RadarSeries.REMOVED, scale),
        )
    }
    val lines =
        if (file.textNeedsMaterialization) {
            file.lineCount
        } else {
            indexes?.cachedTextIndex(file)?.lineCount ?: file.text?.let(::sourceLineCount) ?: return emptyList()
        }
    return listOf(
        JLabel(pluralCount(lines, "line")).apply {
            font = JBFont.small().zoomed(scale)
            foreground = UIUtil.getContextHelpForeground()
            toolTipText = this.text
        },
    )
}

private fun diffCountLabel(
    text: String,
    series: RadarSeries,
    scale: Double,
) = JLabel(text).apply {
    font = JBFont.small().asBold().zoomed(scale)
    foreground = RadarChartPanel.color(series)
}
