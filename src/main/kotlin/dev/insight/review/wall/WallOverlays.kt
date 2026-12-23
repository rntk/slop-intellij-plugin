package dev.insight.review.wall

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import dev.insight.ui.keepFocusWithin
import java.awt.Dimension
import java.awt.Point
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/**
 * What lies over a wall's cards at screen size: each file's Chat tab and chat window, the wall's own chat, and the lists of places
 * a link led to. Keeps which are open, their sizes and their stacking, and places them as the wall scrolls and zooms.
 */
internal class WallOverlays(
    private val host: WallOverlayHost,
    /** Called with whether the wall's own chat is unfolded, each time that changes. */
    private val onCanvasChatToggled: (Boolean) -> Unit,
) : Disposable {
    private val surface: JComponent get() = host.surface
    private val zoom: Double get() = host.zoom

    /** Each block's Chat tab, by path; empty without [chats]. */
    private var chatTabs: Map<String, WallChatTab> = emptyMap()
    private val chatOpen = linkedSetOf<String>()

    /** The unfolded chat windows by file, the one toggled last, and folded ones holding unsent text. */
    private val chatPanels = mutableMapOf<String, WallChatPanel>()
    private val fileChatSizes = mutableMapOf<String, Dimension>()

    /** The wall's own chat window once opened, kept with its draft while folded; it stays open across scopes. */
    private var canvasChatPanel: WallChatPanel? = null
    private var canvasChatSize: Dimension? = null
    private var canvasChatOpen = false

    /** Each card's list of the places a link led to in its file, by path, laid over the card until hidden. */
    private val linkSitesPanels = linkedMapOf<String, WallLinkSitesPanel>()
    private val chatSubscription = host.chats?.subscribe { path -> chatTabs[path]?.repaint() }

    /** Paths of the files whose chat windows are unfolded. */
    val openFileChats: Set<String> get() = chatOpen

    /** Whether any window or list lies over the cards. */
    val anyOpen: Boolean get() = linkSitesPanels.isNotEmpty() || chatOpen.isNotEmpty() || canvasChatOpen

    /** Folds the file chats and drops the link lists, as for a new layout; the chats keep their drafts to be unfolded again. */
    fun reset() {
        chatOpen.clear()
        linkSitesPanels.clear()
    }

    /**
     * Drops what belongs to files no longer among the blocks and gives each block its Chat tab, reusing a tab whose block
     * [isKept]. Returns the tabs, windows and lists the surface should hold.
     */
    fun sync(isKept: (WallBlockView) -> Boolean): List<JComponent> {
        linkSitesPanels.keys.retainAll(host.views.map { it.block.path }.toSet())
        val attached = mutableListOf<JComponent>()
        attached += linkSitesPanels.values
        if (host.chats != null) {
            chatTabs =
                host.views.associate { view ->
                    val path = view.block.path
                    path to (chatTabs[path]?.takeIf { isKept(view) } ?: WallChatTab(host, view))
                }
            attached += chatTabs.values
            chatOpen.retainAll(chatTabs.keys)
            chatPanels.releaseInactive { it in chatOpen }
            attached += chatOpen.map(::chatPanel)
            if (canvasChatOpen) attached += canvasChat()
        }
        return attached
    }

    /** Rereads the links in every chat, after the wall's files changed. */
    fun refreshLinks() {
        chatPanels.values.forEach { it.refreshLinks() }
        canvasChatPanel?.refreshLinks()
    }

    /** Resizes the file chats from the corner that suits the wall's new mode. */
    fun modeChanged() {
        chatPanels.values.forEach { it.resizeAnchor = fileChatResizeAnchor() }
    }

    /** Puts [view]'s Chat tab on its edge and, on the cards canvas, its unfolded chat window beside the tab. */
    fun placeChat(view: WallBlockView) {
        val path = view.block.path
        val tab = chatTabs[path] ?: return
        tab.bounds = chatTabBounds(view.bounds)
        if (host.mode == WallMode.CARDS) {
            chatPanels[path]?.takeIf { path in chatOpen }?.let { panel ->
                panel.setBounds(tab.x + tab.width, view.y, effectiveFileChatWidth(path), effectiveFileChatHeight(path, view.height))
                panel.validate()
            }
        }
    }

    /** The Chat tab hanging off a block's right edge near its top, scaled with the zoom so it stays in the gap. */
    private fun chatTabBounds(block: Rectangle): Rectangle {
        val width = (WallChatTab.WIDTH * zoom).roundToInt().coerceAtLeast(JBUI.scale(4))
        val height = (WallChatTab.HEIGHT * zoom).roundToInt().coerceAtLeast(JBUI.scale(12)).coerceAtMost(block.height.coerceAtLeast(1))
        // One pixel under the block's border, so the tab reads as part of it.
        return Rectangle(block.x + block.width - 1, block.y + (JBUI.scale(10) * zoom).roundToInt(), width, height)
    }

    /** The surface size that holds [base], the blocks' extent, and the open chat windows. */
    fun grow(base: Dimension): Dimension {
        val gap = host.gap
        var width = base.width
        var height = base.height
        // An unfolded chat window may reach past the blocks; the page grows so it can be scrolled to. The skim column keeps
        // them over their blocks.
        if (host.mode == WallMode.CARDS) {
            chatOpen.forEach { path ->
                val view = host.views.firstOrNull { it.block.path == path } ?: return@forEach
                val at = host.position(path) ?: Point(0, 0)
                val x = (at.x * zoom).roundToInt() + view.preferredSize.width + (WallChatTab.WIDTH * zoom).roundToInt()
                val y = (at.y * zoom).roundToInt()
                width = maxOf(width, x + effectiveFileChatWidth(path) + gap)
                height = maxOf(height, y + effectiveFileChatHeight(path, view.preferredSize.height) + gap)
            }
        }
        // The wall's own chat window needs room even on a small wall.
        if (canvasChatOpen) {
            val margin = JBUI.scale(8)
            width = maxOf(width, effectiveCanvasChatWidth() + 2 * margin)
            height = maxOf(height, effectiveCanvasChatHeight(0) + 2 * margin)
        }
        return Dimension(width, height)
    }

    fun showLinkSitesPopup(
        view: WallBlockView,
        sites: WallLinkSites,
        fallbackAnchor: RelativePoint? = null,
    ) {
        val anchor =
            if (view.width > 0 && view.height > 0 && (fallbackAnchor == null || view.isShowing)) {
                val header = (view.metrics.headerHeight * zoom).roundToInt()
                RelativePoint(
                    view,
                    Point((view.width - JBUI.scale(16)).coerceAtLeast(0), (header + JBUI.scale(4)).coerceAtMost(view.height)),
                )
            } else {
                fallbackAnchor ?: host.popupAnchor()
            }
        host.chooseLinkSite(sites, anchor) { site -> followLinkSite(sites.path, site) }
    }

    /** Lists [sites] over their card, replacing any list the card had; each entry scrolls the card to its line. */
    fun showLinkSites(
        sites: WallLinkSites,
        offerPopupIfHidden: Boolean = false,
        popupAnchor: RelativePoint? = null,
    ) {
        if (host.views.none { it.block.path == sites.path }) return
        val existing = linkSitesPanels[sites.path]
        if (existing != null) {
            existing.show(sites)
        } else {
            linkSitesPanels[sites.path] =
                WallLinkSitesPanel(
                    host.labels.id,
                    sites,
                    onSite = { site -> followLinkSite(sites.path, site) },
                    onHide = { hideLinkSites(sites.path) },
                    onRaise = {
                        raiseOverlays(frontLinkSites = sites.path)
                        linkSitesPanels[sites.path]?.repaint()
                    },
                )
        }
        val panel = linkSitesPanels.getValue(sites.path)
        if (panel.parent !== surface) surface.add(panel)
        if (canvasChatOpen) placeCanvasChat()
        if (host.mode == WallMode.SKIM) placeFileChats()
        placeLinkSites()
        raiseOverlays(frontLinkSites = sites.path)
        surface.revalidate()
        surface.repaint()
        if (offerPopupIfHidden && sites.sites.size > 1) {
            val checkPopup = {
                val currentView = host.views.firstOrNull { it.block.path == sites.path }
                val currentPanel = linkSitesPanels[sites.path]
                if (currentView != null && currentView.width > 0 && currentView.height > 0 && currentPanel?.isVisible != true) {
                    showLinkSitesPopup(currentView, currentPanel?.sites ?: sites, popupAnchor)
                }
            }
            host.whenSettled(checkPopup)
        }
    }

    /** Drops the list of link sites over card [path]. */
    fun hideLinkSites(path: String) {
        val panel = linkSitesPanels.remove(path) ?: return
        if (panel.parent === surface) keepFocusWithin(surface) { surface.remove(panel) }
        surface.revalidate()
        surface.repaint()
    }

    /** The list of link sites over card [path], when it has one. */
    fun linkSitesPanel(path: String): WallLinkSitesPanel? = linkSitesPanels[path]

    /** Scrolls card [path] to [site] and marks it as the current entry of its list. */
    fun followLinkSite(
        path: String,
        site: WallLinkSite,
    ) {
        host.followLink(path, site.line..site.line)
        linkSitesPanels[path]?.let { panel ->
            panel.show(panel.sites.copy(current = site.line))
            placeLinkSites()
            raiseOverlays(frontLinkSites = path)
            panel.repaint()
        }
    }

    /**
     * Lays each list of link sites over its card at screen size, avoiding open file chats and the canvas chat;
     * a folded or too-narrow card hides it.
     */
    fun placeLinkSites() {
        if (linkSitesPanels.isEmpty()) return
        val margin = JBUI.scale(8)
        val visibleRect = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
        val visible = WallRect(visibleRect.x, visibleRect.y, visibleRect.width, visibleRect.height)
        val obstacles =
            buildList {
                chatOpen.forEach { chatPath ->
                    chatPanels[chatPath]?.takeIf { it.parent === surface && it.width > 0 && it.height > 0 }?.let { c ->
                        add(WallRect(c.x, c.y, c.width, c.height))
                    }
                }
                canvasChatPanel?.takeIf { canvasChatOpen && it.parent === surface && it.width > 0 && it.height > 0 }?.let { c ->
                    add(WallRect(c.x, c.y, c.width, c.height))
                }
            }
        linkSitesPanels.forEach { (path, panel) ->
            val view = host.views.firstOrNull { it.block.path == path }
            if (view == null || view.isFolded) {
                panel.isVisible = false
                return@forEach
            }
            val header = (view.metrics.headerHeight * zoom).roundToInt()
            val pref = panel.preferredSize
            val placed =
                wallLinkSitesBounds(
                    card = WallRect(view.x, view.y, view.width, view.height),
                    headerHeight = header,
                    visible = visible,
                    surfaceWidth = surface.width,
                    surfaceHeight = surface.height,
                    preferredWidth = pref.width,
                    preferredHeight = pref.height,
                    skim = host.mode == WallMode.SKIM,
                    obstacles = obstacles,
                    margin = margin,
                    maxWidth = JBUI.scale(360),
                    maxHeight = JBUI.scale(220),
                    minWidth = JBUI.scale(140),
                    minHeight = JBUI.scale(36),
                )
            if (placed == null) {
                panel.isVisible = false
                return@forEach
            }
            panel.isVisible = true
            val bounds = Rectangle(placed.x, placed.y, placed.width, placed.height)
            if (panel.bounds != bounds) {
                panel.bounds = bounds
                panel.validate()
                panel.repaint()
            }
        }
    }

    private fun fileChatResizeAnchor(): WallChatResizeAnchor =
        if (host.mode == WallMode.SKIM) WallChatResizeAnchor.TOP_RIGHT else WallChatResizeAnchor.TOP_LEFT

    fun effectiveFileChatWidth(path: String): Int = fileChatSizes[path]?.width ?: wallChatWidth()

    fun effectiveFileChatHeight(
        path: String,
        blockHeight: Int,
    ): Int = fileChatSizes[path]?.height ?: wallChatHeight(blockHeight)

    fun effectiveCanvasChatWidth(): Int = canvasChatSize?.width ?: wallChatWidth()

    private fun effectiveCanvasChatHeight(room: Int): Int = canvasChatSize?.height ?: wallCanvasChatHeight(room)

    /** [path]'s chat window, made when first unfolded. */
    private fun chatPanel(path: String): WallChatPanel =
        chatPanels
            .getOrPut(path) {
                WallChatPanel(
                    path,
                    host.chats!!,
                    host.labels.fileChat(path),
                    host.labels.id,
                    onClose = { if (path in chatOpen) toggleChat(path) },
                    onRaise = {
                        chatPanels[path]?.let {
                            if (it.parent === surface) surface.setComponentZOrder(it, 0)
                            it.repaint()
                        }
                    },
                    navigator = host.textNavigator(path, fromChat = true),
                    resizeAnchor = fileChatResizeAnchor(),
                    onResize = { next ->
                        fileChatSizes[path] = next
                        surface.revalidate()
                        surface.doLayout()
                        surface.repaint()
                    },
                    onResetSize = {
                        fileChatSizes.remove(path)
                        surface.revalidate()
                        surface.doLayout()
                        surface.repaint()
                    },
                    maxResizeSize = {
                        val visible =
                            surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
                        val maxW =
                            if (host.mode == WallMode.SKIM) {
                                val viewW = host.views.firstOrNull { it.block.path == path }?.width ?: visible.width
                                maxOf(viewW - JBUI.scale(16), JBUI.scale(WALL_CHAT_MIN_WIDTH))
                            } else {
                                JBUI.scale(960)
                            }
                        val maxH =
                            if (host.mode == WallMode.SKIM) {
                                maxOf(visible.height - JBUI.scale(48), JBUI.scale(WALL_CHAT_MIN_HEIGHT))
                            } else {
                                JBUI.scale(900)
                            }
                        Dimension(maxW, maxH)
                    },
                )
            }.also { it.resizeAnchor = fileChatResizeAnchor() }

    /** Keeps link-site lists in front of blocks, and unfolded chat windows in front of both. */
    fun raiseOverlays(frontLinkSites: String? = host.activePath) {
        linkSitesPanels.forEach { (path, panel) ->
            if (path != frontLinkSites && panel.parent === surface) surface.setComponentZOrder(panel, 0)
        }
        frontLinkSites?.let { linkSitesPanels[it] }?.takeIf { it.parent === surface }?.let { surface.setComponentZOrder(it, 0) }
        chatOpen.forEach { path -> chatPanels[path]?.takeIf { it.parent === surface }?.let { surface.setComponentZOrder(it, 0) } }
        canvasChatPanel?.takeIf { canvasChatOpen && it.parent === surface }?.let { surface.setComponentZOrder(it, 0) }
    }

    /** The wall's own chat window, made when first unfolded. */
    private fun canvasChat(): WallChatPanel =
        canvasChatPanel ?: WallChatPanel(
            WALL_CANVAS_CHAT,
            host.chats!!,
            host.labels.canvasChat,
            host.labels.id,
            onClose = { if (canvasChatOpen) toggleCanvasChat() },
            onRaise = {
                canvasChatPanel?.let {
                    if (it.parent === surface) surface.setComponentZOrder(it, 0)
                    it.repaint()
                }
            },
            navigator = host.textNavigator(null, fromChat = true),
            resizeAnchor = WallChatResizeAnchor.TOP_RIGHT,
            onResize = { next ->
                canvasChatSize = next
                placeCanvasChat()
                surface.revalidate()
                surface.repaint()
            },
            onResetSize = {
                canvasChatSize = null
                placeCanvasChat()
                surface.revalidate()
                surface.repaint()
            },
            maxResizeSize = {
                val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
                val margin = JBUI.scale(16)
                Dimension(
                    maxOf(visible.width - margin, JBUI.scale(WALL_CHAT_MIN_WIDTH)),
                    maxOf(visible.height - margin, JBUI.scale(WALL_CHAT_MIN_HEIGHT)),
                )
            },
        ).apply { name = "${host.labels.id}-canvas-chat" }.also { canvasChatPanel = it }

    /**
     * Unfolds the wall's own chat about all its files in the visible top-right corner of the wall and focuses its input, or folds
     * it and returns focus to the wall.
     */
    fun toggleCanvasChat() {
        if (host.chats == null) return
        val panel = canvasChat()
        canvasChatOpen = !canvasChatOpen
        if (canvasChatOpen) {
            surface.add(panel)
            surface.setComponentZOrder(panel, 0)
        } else {
            surface.remove(panel)
            surface.requestFocusInWindow()
        }
        onCanvasChatToggled(canvasChatOpen)
        surface.revalidate()
        surface.repaint()
        if (canvasChatOpen) {
            SwingUtilities.invokeLater {
                if (panel.parent !== surface) return@invokeLater
                surface.doLayout()
                panel.input.requestFocusInWindow()
            }
        }
    }

    /** Whether the wall's own chat window is unfolded. */
    fun canvasChatShown(): Boolean = canvasChatOpen

    /** The wall's own chat window, once it has been unfolded. */
    fun canvasChatWindow(): WallChatPanel? = canvasChatPanel

    /** Puts the wall's own chat window in the top-right corner of the part of the wall the page shows, at screen size. */
    fun placeCanvasChat() {
        val panel = canvasChatPanel?.takeIf { canvasChatOpen && it.parent === surface } ?: return
        val margin = JBUI.scale(8)
        val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
        val width = effectiveCanvasChatWidth().coerceAtMost((surface.width - 2 * margin).coerceAtLeast(JBUI.scale(200)))
        val height =
            effectiveCanvasChatHeight(
                visible.height - 2 * margin,
            ).coerceAtMost((surface.height - 2 * margin).coerceAtLeast(JBUI.scale(120)))
        val x =
            (visible.x + visible.width - width - margin)
                .coerceAtLeast(
                    visible.x + margin,
                ).coerceAtMost((surface.width - width - margin).coerceAtLeast(0))
        val y = (visible.y + margin).coerceAtMost((surface.height - height - margin).coerceAtLeast(0))
        if (panel.bounds != Rectangle(x, y, width, height)) {
            panel.setBounds(x, y, width, height)
            panel.validate()
        }
    }

    /**
     * In the skim column, where blocks fill the page's width, puts each unfolded file chat over its block's right side, kept in the
     * part of the block in view while the page scrolls.
     */
    fun placeFileChats() {
        if (chatOpen.isEmpty()) return
        val visible = surface.visibleRect.takeIf { !it.isEmpty } ?: Rectangle(0, 0, surface.width, surface.height)
        val margin = JBUI.scale(8)
        chatOpen.forEach { path ->
            val panel = chatPanels[path]?.takeIf { it.parent === surface } ?: return@forEach
            val view = host.views.firstOrNull { it.block.path == path } ?: return@forEach
            val header = (view.metrics.headerHeight * zoom).roundToInt()
            val width = effectiveFileChatWidth(path).coerceAtMost((view.width - 2 * margin).coerceAtLeast(JBUI.scale(200)))
            val height = fileChatSizes[path]?.height ?: wallCanvasChatHeight(visible.height - header - 2 * margin)
            val x = view.x + view.width - width - margin
            val y =
                (visible.y + header + margin).coerceAtMost(view.y + view.height - height - margin).coerceAtLeast(
                    view.y + header + margin,
                )
            if (panel.bounds != Rectangle(x, y, width, height)) {
                panel.setBounds(x, y, width, height)
                panel.validate()
            }
        }
    }

    /** Unfolds [path]'s chat window beside its block and focuses its input, or folds it and returns focus to the wall. */
    fun toggleChat(path: String) {
        if (host.chats == null || path !in chatTabs) return
        val panel = chatPanel(path)
        if (chatOpen.remove(path)) {
            surface.remove(panel)
            surface.requestFocusInWindow()
        } else {
            chatOpen += path
            surface.add(panel)
            raiseOverlays()
        }
        chatPanels.releaseInactive { it == path || it in chatOpen }
        chatTabs[path]?.isSelected = chatShown(path)
        surface.revalidate()
        surface.repaint()
        if (path in chatOpen) {
            SwingUtilities.invokeLater {
                if (panel.parent !== surface) return@invokeLater
                surface.doLayout()
                if (host.mode == WallMode.CARDS) surface.scrollRectToVisible(panel.bounds)
                panel.input.requestFocusInWindow()
            }
        }
    }

    /** Whether [path]'s chat window is unfolded. */
    fun chatShown(path: String): Boolean = path in chatOpen

    /** [path]'s chat window, while it is unfolded, was toggled last or holds unsent text. */
    fun chatWindow(path: String): WallChatPanel? = chatPanels[path]

    override fun dispose() {
        chatSubscription?.dispose()
        chatPanels.values.forEach(Disposer::dispose)
        chatPanels.clear()
        chatOpen.clear()
        canvasChatPanel?.let(Disposer::dispose)
        canvasChatPanel = null
        canvasChatOpen = false
    }
}
