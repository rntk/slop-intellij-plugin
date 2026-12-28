package dev.insight.canvas

import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.ui.JBUI
import dev.insight.ui.FloatingPanel
import dev.insight.ui.keyboardReachable
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.KeyStroke

/** How much one press of a zoom button or key zooms. */
internal const val CANVAS_ZOOM_STEP = 1.2

/** What the canvas's floating controls do, besides zooming its [CanvasViewport]. */
internal interface CanvasControlCommands {
    fun toggleAssistant()

    /** Lists the saved sessions of every file. */
    fun openSessions()

    /** Offers what can be done with this session, below [anchor]. */
    fun showSessionMenu(anchor: JComponent)

    fun findCard()

    fun refresh()

    fun loadMore()

    fun foldAll()
}

/**
 * The controls floating over the canvas's top right corner: its commands, zoom and status line. The assistant's toggle is
 * shown only when the session [hasAssistant]. Cards are loaded [loadChunk] at a time.
 */
internal class CanvasControls(
    private val viewport: CanvasViewport,
    private val loadChunk: Int,
    hasAssistant: Boolean,
    private val commands: CanvasControlCommands,
) : FloatingPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)) {
    private val status =
        JLabel().apply {
            name = "canvas-status"
            isVisible = false
        }
    private val zoomLevel = JLabel("100%")
    private val sessions =
        JButton("Sessions").apply {
            keyboardReachable()
            toolTipText = "Browse saved canvas sessions and search by file name"
            addActionListener { commands.openSessions() }
        }
    private val sessionActions =
        JButton("Session ▾").apply {
            keyboardReachable()
            toolTipText = "Start a new session, switch to another saved session of this file, or delete this one"
            addActionListener { commands.showSessionMenu(this) }
        }
    private val findCard =
        JButton("Find card").apply {
            keyboardReachable()
            toolTipText =
                "Fuzzy search the cards on the canvas and move to one (Ctrl/⌘ + F outside source text, where it finds in the text)"
            addActionListener { commands.findCard() }
        }
    private val refreshButton =
        JButton("Refresh").apply {
            name = "canvas-refresh"
            keyboardReachable()
            toolTipText = "Read the code again after it changed, keeping the cards, chats and layout"
            addActionListener { commands.refresh() }
        }
    private val loadMoreButton =
        JButton().apply {
            name = "canvas-load-more"
            isVisible = false
            keyboardReachable()
            addActionListener { commands.loadMore() }
        }
    private val assistantButton =
        JButton("Assistant").apply {
            name = "canvas-assistant-toggle"
            keyboardReachable()
            toolTipText = "Show or hide the board assistant, which answers about the whole board ($ASSISTANT_SHORTCUT_TEXT)"
            isVisible = hasAssistant
            addActionListener { commands.toggleAssistant() }
        }

    /** Where the card search opens. */
    val searchAnchor: JComponent get() = findCard

    var refreshEnabled: Boolean
        get() = refreshButton.isEnabled
        set(value) {
            refreshButton.isEnabled = value
        }

    /** Whether the assistant's toggle shows it as open. */
    var assistantOpen: Boolean
        get() = assistantButton.isSelected
        set(value) {
            assistantButton.isSelected = value
        }

    init {
        add(assistantButton)
        add(sessions)
        add(sessionActions)
        add(findCard)
        add(refreshButton)
        add(loadMoreButton)
        add(
            JButton("Fold all").apply {
                keyboardReachable()
                toolTipText = "Fold the file and every card's summary, source and chat; again to unfold them"
                addActionListener { commands.foldAll() }
            },
        )
        add(
            JButton("−").apply {
                keyboardReachable()
                toolTipText = "Zoom out (− or Ctrl/⌘ + wheel)"
                accessibleContext.accessibleName = "Zoom out"
                addActionListener { viewport.zoomStep(1 / CANVAS_ZOOM_STEP) }
            },
        )
        add(zoomLevel.apply { toolTipText = "Reset zoom (0)" }.onLeftClick { viewport.glideZoom(1.0) })
        add(
            JButton("+").apply {
                keyboardReachable()
                toolTipText = "Zoom in (+ or Ctrl/⌘ + wheel)"
                accessibleContext.accessibleName = "Zoom in"
                addActionListener { viewport.zoomStep(CANVAS_ZOOM_STEP) }
            },
        )
        add(status)
        add(
            JLabel("?").apply {
                font = font.deriveFont(Font.BOLD)
                toolTipText = canvasHelpHtml
            },
        )
    }

    /** Shows [text] in the status line, or hides the line when it is blank. */
    fun showStatus(text: String) {
        status.text = text
        status.isVisible = text.isNotBlank()
        revalidate()
        repaint()
    }

    fun showZoom(zoom: Double) {
        zoomLevel.text = canvasZoomLabel(zoom)
    }

    /** Offers to load the [remaining] cards after the [loaded] ones, unless none remain or some are [loading] already. */
    fun showLoadMore(
        loaded: Int,
        remaining: Int,
        loading: Boolean,
    ) {
        if (remaining > 0) {
            loadMoreButton.text = if (loading) "Loading…" else "Load more ($loaded / ${loaded + remaining})"
            loadMoreButton.isEnabled = !loading
            loadMoreButton.toolTipText =
                if (remaining <= loadChunk) {
                    "Load the remaining $remaining cards"
                } else {
                    "Load the next $loadChunk of $remaining remaining cards"
                }
        }
        loadMoreButton.isVisible = remaining > 0
        revalidate()
        repaint()
    }

    companion object {
        val ASSISTANT_SHORTCUT: KeyStroke = KeyStroke.getKeyStroke(if (SystemInfo.isMac) "ctrl alt A" else "alt shift A")
        private val ASSISTANT_SHORTCUT_TEXT: String = KeymapUtil.getKeystrokeText(ASSISTANT_SHORTCUT)
    }
}
