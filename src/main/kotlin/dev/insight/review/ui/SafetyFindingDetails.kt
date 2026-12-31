package dev.insight.review.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import dev.insight.core.describeFailure
import dev.insight.core.runCatchingReported
import dev.insight.model.normalizeLineSeparators
import dev.insight.review.safety.SafetyFinding
import dev.insight.review.safety.TriagedFinding
import dev.insight.ui.accessibleAs
import dev.insight.ui.installContextKeys
import dev.insight.ui.onThemeChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTextPane
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

private val DETAILS_LOG = logger<SafetyFindingDetails>()

/** The selected finding beside the list: what was reported, and the source with the cited lines marked. EDT. */
internal class SafetyFindingDetails(
    private val session: SafetySession,
    private val scope: CoroutineScope,
    parent: Disposable,
    focusFallback: JComponent,
    actions: List<JButton>,
) {
    private var shown: TriagedFinding? = null
    private var stale = false
    private var loading: Job? = null

    val locationLink =
        ActionLink("") { shown?.let { session.open(it.keyed) } }.apply {
            name = "safety-finding-location"
            putClientProperty("html.disable", true)
            toolTipText = "Open at this place"
            installContextPopup(this, ::locationMenu)
            installContextKeys(
                this,
                showMenu = { at -> locationMenu(at).takeIf { it.componentCount > 0 }?.show(this, at.point.x, at.point.y) },
                showPicker = { at -> locationMenu(at).pickContext(this, at) },
            )
        }

    private fun locationMenu(at: RelativePoint): JPopupMenu =
        JPopupMenu().apply { shown?.let { addSafetyContext(session.project, locationLink, at, safetyPlaces(session, listOf(it))) } }

    /** One styled text rather than labels: it can be selected and copied, wraps, and never reads HTML. */
    val text =
        JTextPane().apply {
            name = "safety-finding-text"
            isEditable = false
            isOpaque = false
            border = JBUI.Borders.empty(4, 10, 10, 10)
            accessibleAs("Finding")
        }

    val sourceNote =
        plainText("safety-finding-source-note").apply {
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(4, 10)
            isVisible = false
        }

    val source = SafetyEvidenceView(session.project, "Source of the finding", focusFallback).also { Disposer.register(parent, it) }

    private val locationRow =
        JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(0, 10, 2, 10)
            add(locationLink, BorderLayout.WEST)
        }

    val component: JComponent =
        JPanel(BorderLayout()).apply {
            name = "safety-finding-details"
            minimumSize = JBUI.size(220, 80)
            add(
                JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(6))).apply { actions.forEach(::add) },
                BorderLayout.NORTH,
            )
            add(
                JBSplitter(true, 0.4f).apply {
                    firstComponent =
                        JPanel(BorderLayout()).apply {
                            add(locationRow, BorderLayout.NORTH)
                            add(JBScrollPane(text).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
                        }
                    secondComponent =
                        JPanel(BorderLayout()).apply {
                            border = JBUI.Borders.customLineTop(JBColor.border())
                            add(sourceNote, BorderLayout.NORTH)
                            add(source.component, BorderLayout.CENTER)
                        }
                },
                BorderLayout.CENTER,
            )
        }

    init {
        // The fonts of styled text do not follow the theme by themselves.
        onThemeChange(parent) { shown?.let { showText(safetyDetailsText(it)) } }
    }

    /** Shows [item]. Text and source are kept when nothing about them changed, so reading is not disturbed by a run. */
    fun show(item: TriagedFinding) {
        val previous = shown
        val wasStale = stale
        stale = session.progress(item.finding.source).stale
        shown = item
        if (previous != item) {
            locationRow.isVisible = true
            locationLink.text = item.finding.location.label
            showText(safetyDetailsText(item))
        }
        if (previous?.finding != item.finding || stale != wasStale) load(item.finding)
    }

    /** Shows [message] while there is not exactly one finding to show. */
    fun showMessage(message: String) {
        shown = null
        loading?.cancel()
        locationRow.isVisible = false
        val document = text.styledDocument
        document.remove(0, document.length)
        document.insertString(0, message, style(UIUtil.getContextHelpForeground()))
        note(null)
        source.message("")
    }

    private fun showText(details: SafetyDetailsText) {
        val document = text.styledDocument
        document.remove(0, document.length)

        fun add(
            text: String,
            style: SimpleAttributeSet,
        ) = document.insertString(document.length, text, style)
        val normal = style(UIUtil.getLabelForeground())
        val muted = style(UIUtil.getContextHelpForeground())
        add(details.title + "\n", style(UIUtil.getLabelForeground(), bold = true, larger = 2))
        add(details.facts + "\n", muted)
        details.dismissal?.let { add(it + "\n", muted) }
        details.warnings.forEach { add("\nWarning: $it\n", style(NamedColorUtil.getErrorForeground(), bold = true)) }
        if (details.detail.isNotEmpty()) add("\n${details.detail}\n", normal)
        details.suggestion?.let {
            add("\nSuggestion\n", style(UIUtil.getLabelForeground(), bold = true))
            add(it, normal)
        }
        text.caretPosition = 0
    }

    private fun style(
        color: Color,
        bold: Boolean = false,
        larger: Int = 0,
    ) = SimpleAttributeSet().apply {
        val font = JBFont.label()
        StyleConstants.setFontFamily(this, font.family)
        StyleConstants.setFontSize(this, font.size + JBUI.scale(larger))
        StyleConstants.setBold(this, bold)
        StyleConstants.setForeground(this, color)
    }

    private fun note(text: String?) {
        sourceNote.text = text.orEmpty()
        sourceNote.isVisible = text != null
    }

    private fun load(finding: SafetyFinding) {
        loading?.cancel()
        loading =
            scope.launch {
                // Only when loading is slow, so moving through the list does not flicker.
                val waiting =
                    launch {
                        delay(200)
                        note(null)
                        source.message("Loading the source…")
                    }
                val result =
                    runCatchingReported(DETAILS_LOG, "Could not load the source of a finding") {
                        session.evidence(finding.location.path)?.let { evidence ->
                            withContext(Dispatchers.Default) {
                                SafetySourceText.of(evidence) to
                                    safetyEvidenceRows(evidence, finding.location)
                            }
                        }
                    }
                waiting.cancel()
                val loaded = result.getOrNull()
                if (loaded != null) showSource(finding, loaded.first, loaded.second) else showExcerpt(finding, result.exceptionOrNull())
            }
    }

    private fun showSource(
        finding: SafetyFinding,
        text: SafetySourceText,
        rows: List<IntRange>,
    ) {
        note(
            when {
                stale -> "The review changed after this check, so the marked lines may be off."
                finding.location.lines == null -> "The finding names the file but no line."
                rows.isEmpty() && text.isPatch -> "The cited lines are not in this diff."
                rows.isEmpty() -> "The cited lines are not in this file."
                else -> null
            },
        )
        source.show(text, mapOf(SafetyRowMark.CITED to rows), rows.firstOrNull()?.first ?: 1)
    }

    private fun showExcerpt(
        finding: SafetyFinding,
        failure: Throwable?,
    ) {
        val reason =
            failure?.let { "The file could not be read: ${describeFailure(it)}." }
                ?: "The file is no longer in this review or cannot be read."
        if (finding.excerpt.isBlank()) {
            note(null)
            source.message(reason)
            return
        }
        note("$reason This is the text the finding cites.")
        val excerpt = normalizeLineSeparators(finding.excerpt)
        source.show(SafetySourceText(finding.location.path, excerpt, isPatch = false), emptyMap(), 1)
    }
}
