package dev.insight.ui

import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import java.awt.Color

private val LIGHT_TEXT = JBColor(Color.WHITE, Color.WHITE)
private val DARK_TEXT = JBColor(Color(0x1E1E1E), Color(0x1E1E1E))

/** Text color that stays readable on [fill]: white on a dark fill, near-black on a light one. Resolve per paint, do not cache. */
internal fun contrastTextOn(fill: Color): Color = if (ColorUtil.isDark(fill)) LIGHT_TEXT else DARK_TEXT
