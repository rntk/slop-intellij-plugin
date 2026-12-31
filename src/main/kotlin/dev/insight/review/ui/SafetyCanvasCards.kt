package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.InplaceButton
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import dev.insight.review.CanvasTabKey.SafetyPage
import java.awt.BorderLayout
import java.awt.Cursor
import javax.swing.JComponent
import javax.swing.JPanel

/** The Safety pages on the canvas and the state they share. */
internal data class SafetyCard(
    val session: SafetySession,
    val pages: Set<SafetyPage>,
)

/**
 * The cards of the open Safety pages. A page follows its session by itself, so its card stays the same component until the
 * page is closed: a rebuild of the canvas then loses neither a selection nor typed text.
 */
internal class SafetyCanvasCards(
    private val close: (SafetyPage) -> Unit,
) : Disposable {
    private class OpenPage(
        val card: JPanel,
        val owner: Disposable,
    )

    private val open = LinkedHashMap<SafetyPage, OpenPage>()

    /** Disposes the pages that are no longer in [content]. */
    fun update(content: SafetyCard?) {
        val closed = open.keys - content?.pages.orEmpty()
        closed.forEach { page -> open.remove(page)?.let { Disposer.dispose(it.owner) } }
    }

    fun card(
        content: SafetyCard,
        page: SafetyPage,
    ): JPanel =
        open
            .getOrPut(page) {
                val owner = Disposer.newDisposable(this, page.title)
                OpenPage(card(page, component(content.session, page, owner)), owner)
            }.card

    private fun component(
        session: SafetySession,
        page: SafetyPage,
        owner: Disposable,
    ): JComponent =
        when (page) {
            SafetyPage.FINDINGS -> SafetyFindingsPage(session, owner).component
            SafetyPage.SCANNERS -> SafetyScannersPage(session, owner).component
            SafetyPage.LLM_SCAN -> SafetyLlmPage(session, owner).component
            SafetyPage.CHECKS -> SafetyChecksPage(session, owner).component
        }

    private fun card(
        page: SafetyPage,
        content: JComponent,
    ): JPanel =
        JPanel(BorderLayout()).apply {
            name = "safety-card"
            putClientProperty(FILLS_VIEWPORT, true)
            add(
                JPanel(BorderLayout()).apply {
                    border = JBUI.Borders.empty(6, 8, 0, 8)
                    add(JBLabel(page.title).apply { font = JBFont.label().asBold() }, BorderLayout.WEST)
                    add(
                        InplaceButton(
                            IconButton("Close ${page.label} page", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered),
                        ) { close(page) }
                            .apply { cursor = Cursor.getDefaultCursor() },
                        BorderLayout.EAST,
                    )
                },
                BorderLayout.NORTH,
            )
            add(content, BorderLayout.CENTER)
        }

    override fun dispose() = open.clear()
}
