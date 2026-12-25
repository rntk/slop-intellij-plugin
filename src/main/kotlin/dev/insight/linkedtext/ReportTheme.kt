package dev.insight.linkedtext

import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Color

/** The current IDE theme's colors for rendered report text. */
internal fun reportThemeColors(): ReportThemeColors {
    val bg = UIUtil.getListBackground()
    val fg = UIUtil.getLabelForeground()
    val muted = UIUtil.getContextHelpForeground()
    val border = JBColor.border()
    val linkFg = JBUI.CurrentTheme.Link.Foreground.ENABLED
    val codeBg = JBColor(Color(0xF2F4F7), Color(0x2B2D30))
    val codeBlockBg = JBColor(Color(0xF6F8FA), Color(0x26282E))
    val linkBg = JBColor(Color(0xEEF4FF), Color(0x263449))
    val ambigBg = JBColor(Color(0xFFF4E5), Color(0x453520))
    val tableHeaderBg = JBColor(Color(0xF5F7FA), Color(0x32343A))
    return ReportThemeColors(
        text = "#${ColorUtil.toHex(fg)}",
        muted = "#${ColorUtil.toHex(muted)}",
        background = "#${ColorUtil.toHex(bg)}",
        codeBg = "#${ColorUtil.toHex(codeBg)}",
        codeBlockBg = "#${ColorUtil.toHex(codeBlockBg)}",
        border = "#${ColorUtil.toHex(border)}",
        linkFg = "#${ColorUtil.toHex(linkFg)}",
        linkBg = "#${ColorUtil.toHex(linkBg)}",
        ambiguousLinkBg = "#${ColorUtil.toHex(ambigBg)}",
        tableHeaderBg = "#${ColorUtil.toHex(tableHeaderBg)}",
    )
}
