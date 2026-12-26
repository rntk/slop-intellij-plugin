package dev.insight.canvas

import javax.swing.Timer

/** A card as [CanvasEditorPool] sees it: its source editor can be paused, keeping the card's place and size, and made again. */
internal interface CanvasPooledCard {
    val id: String

    /** Whether the card's source editor is paused. */
    val hibernated: Boolean

    /** Whether the card has a source editor, paused or not. */
    val hasSourceEditor: Boolean

    /** How many editors the card holds now: its source's and its diff's. */
    val activeEditors: Int

    /** Whether work or a drag needs the card's editor. */
    val busy: Boolean

    /** Whether the card can pause its editor now; never while [busy]. */
    val canHibernate: Boolean

    fun hibernateSource()

    fun materializeSource()
}

/** What [CanvasEditorPool] needs to know of the canvas whose cards it manages. */
internal interface CanvasEditorPoolHost {
    /** Whether the cards are shown and settled; until then the pool leaves them alone. */
    val ready: Boolean
    val cards: Collection<CanvasPooledCard>

    /** The part of the canvas in view. */
    val viewport: CanvasViewportRect

    /** Cards the reader is at, whose editors stay however far away they are. */
    val current: Set<String>

    /** Where [card] is on the canvas, or will be once it stops gliding. */
    fun bounds(card: CanvasPooledCard): CanvasCardBounds

    /** Whether something the card itself does not know of needs its editor, such as a selection, which would be lost. */
    fun holds(cardId: String): Boolean

    /** Editors were paused or made again. */
    fun changed()
}

/**
 * Keeps only the source editors near the view, at most [limit], as each is heavy; the other cards' editors are paused.
 * While the canvas's tab is hidden, nearly all are, after a short delay. EDT.
 */
internal class CanvasEditorPool(
    private val host: CanvasEditorPoolHost,
    private val limit: Int = CANVAS_ACTIVE_EDITOR_LIMIT,
    private val target: Int = CANVAS_ACTIVE_EDITOR_TARGET,
) {
    private var tabSelected = true
    private var disposed = false

    /** The paused card the reader asked to see, which stays active until it is removed or another is asked for. */
    private var requested: String? = null
    private val sync = Timer(120) { reconcile() }.apply { isRepeats = false }
    private val hiddenHibernate = Timer(HIDDEN_HIBERNATE_DELAY_MS) { hibernateHidden() }.apply { isRepeats = false }
    val hiddenHibernateScheduled: Boolean get() = hiddenHibernate.isRunning

    /** Whether another card may be shown with its editor right away. */
    val hasRoom: Boolean get() = host.cards.sumOf { it.activeEditors } < limit

    /** Updates whether the canvas's editor tab is currently selected; hidden tabs hibernate non-pinned editors after a short delay. */
    fun setTabSelected(selected: Boolean) {
        if (disposed) return
        tabSelected = selected
        if (selected) {
            hiddenHibernate.stop()
            reconcile()
        } else {
            hiddenHibernate.restart()
        }
    }

    /** Loads the source of paused [card], which the reader asked to see. */
    fun show(card: CanvasPooledCard) {
        requested = card.id
        card.materializeSource()
        reconcileSoon()
    }

    /** Card [cardId] was removed. */
    fun forget(cardId: String) {
        if (requested == cardId) requested = null
    }

    /** Reconciles once the view or the cards have stopped moving for a moment. */
    fun reconcileSoon() = sync.restart()

    /** While the tab is hidden, plans to pause the editors that no longer need to stay; does nothing while it is shown. */
    fun scheduleHiddenHibernate() {
        if (disposed || !host.ready || tabSelected || hiddenHibernate.isRunning) return
        if (host.cards.any(::hibernatesWhenHidden)) hiddenHibernate.restart()
    }

    private fun hibernatesWhenHidden(card: CanvasPooledCard) = !card.hibernated && card.canHibernate && !host.holds(card.id)

    /** Hibernates editors while this canvas tab is hidden, except those the host holds. */
    fun hibernateHidden() {
        hiddenHibernate.stop()
        if (disposed || !host.ready || tabSelected) return
        var changed = false
        for (card in host.cards) {
            if (hibernatesWhenHidden(card)) {
                card.hibernateSource()
                changed = true
            }
        }
        if (changed) host.changed()
    }

    /** Reconciles off-screen editor hibernation and near-viewport materialization. */
    fun reconcile() {
        if (disposed || !host.ready) return
        if (!tabSelected) {
            scheduleHiddenHibernate()
            return
        }
        val viewport = host.viewport
        if (viewport.width <= 0 || viewport.height <= 0) return
        val tracked = host.cards.filter { it.hibernated || it.hasSourceEditor }.associateBy { it.id }
        val pinned =
            buildSet {
                add(CANVAS_ROOT)
                addAll(host.current)
                requested?.let(::add)
                tracked.values.filter { it.busy || host.holds(it.id) }.forEach { add(it.id) }
            }
        val materialized = tracked.values.filter { !it.hibernated }.mapTo(hashSetOf()) { it.id }
        val plan = selectActiveEditorCards(tracked.values.map(host::bounds), viewport, materialized, pinned, limit, target)
        if (plan.hibernate.isEmpty() && plan.materialize.isEmpty()) return
        plan.hibernate.forEach { tracked[it]?.hibernateSource() }
        plan.materialize.forEach { tracked[it]?.materializeSource() }
        host.changed()
    }

    fun dispose() {
        disposed = true
        sync.stop()
        hiddenHibernate.stop()
    }

    private companion object {
        const val HIDDEN_HIBERNATE_DELAY_MS = 5_000
    }
}
