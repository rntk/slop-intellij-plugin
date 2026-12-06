package dev.insight.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasSessionPresentationTest {
    private val model = CanvasSessionModel(CanvasSession.new("Root.kt", "Root.kt"))
    private val parent = open(CANVAS_ROOT, 0)
    private val child = open(parent.id, 0)
    private val sibling = open(CANVAS_ROOT, 1)
    private val presentation = CanvasSessionPresentation(model, chunkSize = 1)

    @Test
    fun loadsAnAncestorClosedSubsetAndDropsRemovedCardsFromAnInFlightBatch() {
        presentation.initialize(includeAll = false)
        assertEquals(listOf(CANVAS_ROOT, parent.id), presentation.loadedCards.map(CanvasCard::id))
        assertEquals(listOf(child), presentation.nextChunk(parent.id))
        assertEquals(listOf(sibling), presentation.unloadedChain(sibling.id))

        model.remove(parent.id)
        presentation.reconcile()
        assertTrue(presentation.accept(listOf(parent, child)).isEmpty())
        assertEquals(listOf(sibling), presentation.accept(listOf(sibling)))
        assertEquals(listOf(CANVAS_ROOT, sibling.id), presentation.loadedCards.map(CanvasCard::id))
    }

    @Test
    fun stepsFromFocusAndRecoversTheTrailWhenAnOpenBranchCloses() {
        presentation.initialize(includeAll = true)
        presentation.select(child.id)
        presentation.focus(sibling.id)
        assertEquals(CANVAS_ROOT, presentation.step(forward = true))

        presentation.focus(child.id)
        presentation.reveal(child.id)
        model.remove(child.id)
        presentation.reconcile()
        assertNull(presentation.focusedId)
        assertNull(presentation.revealedId)
        assertEquals(listOf(CANVAS_ROOT, parent.id), presentation.trail)
        assertEquals(sibling.id, presentation.step(forward = true))
    }

    private fun open(
        parentId: String,
        offset: Int,
    ): CanvasCard = model.open(parentId, CardKind.SELECTION, CardAnchor(offset, offset + 1, 0), "Root.kt", 0, "x")
}
