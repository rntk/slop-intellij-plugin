package dev.insight.canvas

/** Session state shared by the canvas views. Accessed on the session's UI thread. */
internal class CanvasSessionPresentation(
    private val model: CanvasSessionModel,
    private val chunkSize: Int,
) {
    private val loaded = linkedSetOf<String>()
    val loadedIds: Set<String> get() = loaded
    val loadedCards: List<CanvasCard> get() = model.cards.filter { it.id in loaded }

    private var current = CANVAS_ROOT
    var trail: List<String> = listOf(CANVAS_ROOT)
        private set
    var focusedId: String? = null
        private set
    var revealedId: String? = null
        private set

    fun initialize(includeAll: Boolean) {
        loaded.clear()
        loaded.addAll(if (includeAll) model.cards.map(CanvasCard::id) else selectInitialLoadedCards(model.cards, chunkSize))
    }

    fun nextChunk(branchParentId: String?): List<CanvasCard> = selectNextLoadedCards(model.cards, loaded, chunkSize, branchParentId)

    fun unloadedChain(cardId: String): List<CanvasCard> = selectChainToLoad(model.cards, loaded, cardId)

    fun accept(cards: List<CanvasCard>): List<CanvasCard> =
        cards.mapNotNull { card ->
            val live = model.card(card.id) ?: return@mapNotNull null
            if (live.parentId != null && live.parentId !in loaded) return@mapNotNull null
            loaded += live.id
            live
        }

    fun reconcile() {
        loaded.retainAll { model.card(it) != null }
        if (focusedId !in loaded) focusedId = null
        if (revealedId !in loaded) revealedId = null
        if (model.card(current) == null) current = trail.lastOrNull { model.card(it) != null } ?: CANVAS_ROOT
        updateTrail()
    }

    fun focus(cardId: String?) {
        focusedId = cardId?.takeIf { it in loaded }
    }

    fun reveal(cardId: String?) {
        revealedId = cardId?.takeIf { it in loaded }
    }

    fun select(cardId: String): Boolean {
        current = cardId.takeIf { model.card(it) != null } ?: CANVAS_ROOT
        val previous = trail
        updateTrail()
        return trail != previous
    }

    private fun updateTrail() {
        trail = model.chain(current).map(CanvasCard::id).ifEmpty { listOf(CANVAS_ROOT) }
    }

    fun step(forward: Boolean): String? {
        val order = loadedCards.map(CanvasCard::id)
        if (order.isEmpty()) return null
        val index = order.indexOf(focusedId ?: current).coerceAtLeast(0)
        return order[Math.floorMod(index + if (forward) 1 else -1, order.size)]
    }

    fun foldAll() {
        val sections = listOf(CardSection.SUMMARY, CardSection.SOURCE, CardSection.CHAT)
        val cards = loadedCards
        val fold = !cards.all { it.folded.containsAll(sections) }
        for (card in cards) for (section in sections) model.setFolded(card.id, section, fold)
    }
}
