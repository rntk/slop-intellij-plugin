package dev.insight.review.wall

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Splitter
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.EdtRule
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.RunsInEdt
import dev.insight.review.WallChatText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import javax.swing.JLabel
import javax.swing.JPanel

@RunsInEdt
class WallChatDockTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @get:Rule
    val edt = EdtRule()

    private val project =
        java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { _, method, _ ->
            if (method.name == "toString") "test project" else null
        } as Project
    private val scope = CoroutineScope(SupervisorJob())
    private val chats = silentWallChats(project, scope)
    private val split = Splitter()
    private val header = JLabel("Header")
    private val created = mutableListOf<String>()
    private val disposed = mutableListOf<String>()
    private val focused = mutableListOf<String?>()
    private val closers = mutableMapOf<String, () -> Unit>()
    private var closes = 0
    private val dock: WallChatDock =
        WallChatDock(JPanel(), header, split, onClose = ::close, focusInput = { focused += it.name })

    private fun close() {
        closes++
        dock.hide()
    }

    @After
    fun tearDown() {
        Disposer.dispose(dock)
        Disposer.dispose(chats)
        scope.cancel()
    }

    private fun show(key: String): WallChatPanel {
        dock.show(key) { onClose ->
            created += key
            closers[key] = onClose
            WallChatPanel(key, chats, WallChatText(key, "", "", "", ""), id = "test", onClose = onClose).also {
                Disposer.register(it) { disposed += key }
            }
        }
        return dock.shownWindow!!
    }

    private fun docked() = dock.component.components.toList()

    @Test
    fun `a key's window is made once and docked below the header`() {
        val window = show("a")
        assertSame(window, show("a"))
        assertEquals(listOf("a"), created)
        assertEquals(listOf(header, window), docked())
        assertSame(dock.component, split.secondComponent)
    }

    @Test
    fun `switching disposes a window without a draft and keeps one with a draft`() {
        val draft = show("a")
        draft.input.text = "Unsent"
        val empty = show("b")
        assertEquals(listOf(header, empty), docked())
        assertSame(draft, dock.window("a"))

        assertSame(draft, show("a"))
        assertEquals(listOf("b"), disposed)
        assertNull(dock.window("b"))
        assertNotSame(empty, show("b"))
    }

    @Test
    fun `hiding keeps the window for the next show`() {
        val window = show("a")
        dock.hide()
        assertNull(dock.shownKey)
        assertNull(split.secondComponent)
        assertEquals(listOf(header), docked())
        assertSame(window, dock.window("a"))
        assertTrue(disposed.isEmpty())

        assertSame(window, show("a"))
        assertEquals(listOf(header, window), docked())
        assertSame(dock.component, split.secondComponent)
    }

    @Test
    fun `clearing disposes the windows without drafts`() {
        show("a").input.text = "Unsent"
        show("b")
        dock.clear()
        assertNull(dock.shownKey)
        assertEquals(listOf("b"), disposed)
        assertEquals(listOf(header), docked())
    }

    @Test
    fun `only the shown window can close the dock`() {
        show("a").input.text = "Unsent"
        show("b")
        closers.getValue("a")()
        assertEquals(0, closes)
        assertEquals("b", dock.shownKey)

        closers.getValue("b")()
        closers.getValue("b")()
        assertEquals(1, closes)
        assertNull(dock.shownKey)
    }

    @Test
    fun `focus goes to the window still shown and to none once hidden`() {
        show("a")
        val shown = show("b")
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(listOf(shown.name), focused)

        show("a")
        dock.hide()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals(listOf(shown.name), focused)
    }

    @Test
    fun `disposing disposes every window`() {
        show("a").input.text = "Unsent"
        show("b")
        Disposer.dispose(dock)
        assertEquals(setOf("a", "b"), disposed.toSet())
        assertNull(dock.shownKey)
        assertNull(dock.window("a"))
    }
}
