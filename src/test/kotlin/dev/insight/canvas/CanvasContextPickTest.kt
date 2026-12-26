package dev.insight.canvas

import dev.insight.agent.SourceSide
import dev.insight.context.CodeContext
import dev.insight.context.ContextData
import dev.insight.context.ContextKeys
import dev.insight.context.ContextOrigin
import dev.insight.context.ContextPick
import dev.insight.context.ContextScopeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CanvasContextPickTest {
    private val model = CanvasSessionModel(CanvasSession.new("Main.kt"))
    private val store = model.open(CANVAS_ROOT, CardKind.SELECTION, CardAnchor(0, 1, 0), "Store.kt", 0, "class Store")

    @Test
    fun `the card's walk joins the file's scopes and names its files`() {
        val file = filePick("Store.kt")
        val pick = canvasContextPick(model.session, store.id, file, defaultToWalk = false) { "/project/$it" }!!

        assertEquals(listOf(ContextScopeKind.FILE, ContextScopeKind.LINE, ContextScopeKind.CHANGE), pick.candidates.map { it.kind })
        assertEquals("The file's own default stays", 1, pick.defaultIndex)
        assertSame(file.data, pick.data)
        assertEquals(
            setOf("Main.kt" to "/project/Main.kt", "Store.kt" to "/project/Store.kt"),
            pick.data[ContextKeys.LINKED_FILES]!!.map { it.path to it.absolutePath }.toSet(),
        )
        assertEquals(2, canvasContextPick(model.session, store.id, file, defaultToWalk = true) { null }!!.defaultIndex)
    }

    @Test
    fun `a file that is all of the canvas adds no scopes of its own`() {
        val alone = CanvasSession.new("Main.kt")
        val pick = canvasContextPick(alone, CANVAS_ROOT, filePick("Main.kt"), defaultToWalk = true) { null }!!

        assertEquals(listOf(ContextScopeKind.FILE, ContextScopeKind.LINE), pick.candidates.map { it.kind })
        assertEquals("Without a walk the usual default applies", 1, pick.defaultIndex)
        assertFalse(ContextKeys.LINKED_FILES in pick.data)
    }

    @Test
    fun `a missing file leaves the canvas's scopes, if any`() {
        val pick = canvasContextPick(model.session, store.id, null, defaultToWalk = false) { null }!!
        assertTrue(pick.candidates.all { it.kind == ContextScopeKind.CHANGE })

        val directory = CanvasSession.new("src", directory = true)
        assertNull(canvasContextPick(directory, CANVAS_ROOT, null, defaultToWalk = true) { null })
    }

    private fun filePick(path: String) =
        ContextPick(
            ContextOrigin.OTHER,
            listOf(ContextScopeKind.FILE, ContextScopeKind.LINE).map { CodeContext(it, "", path, null, null, SourceSide.CURRENT, "") },
            ContextData(),
        )
}
