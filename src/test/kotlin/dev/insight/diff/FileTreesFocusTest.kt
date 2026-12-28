package dev.insight.diff

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.model.ReviewFile
import java.awt.Component
import java.awt.DefaultKeyboardFocusManager
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import javax.swing.JComponent
import javax.swing.JTree

class FileTreesFocusTest : BasePlatformTestCase() {
    private val opened = mutableListOf<String>()
    private val included = mutableListOf<String>()
    private val changed by lazy {
        ChangedFilesTree(onSelection = {}, onOpen = { opened += it.path }).apply {
            showFiles(listOf("a.kt", "b.kt").map { ReviewFile(it, "/project/$it", null, "modified", "", "fp-$it") })
        }
    }
    private val untracked by lazy {
        UntrackedFilesTree { file, selected -> if (selected) included += file.path }.apply {
            showFiles(listOf("a.kt", "b.kt").map { UntrackedFile(it, "/project/$it") }, emptySet())
        }
    }

    fun testFocusShowsOnTheFirstRowWithoutSelectingIt() {
        for (tree in listOf<JTree>(changed, untracked)) {
            tree.setSize(200, 100)
            val idle = pixels(tree)
            val focused = withFocus(tree) { pixels(tree) }
            val differing = idle.indices.filter { idle[it] != focused[it] }.map { it / 200 }
            val row = tree.getRowBounds(0)
            assertFalse("The focus is visible", differing.isEmpty())
            assertTrue("Only the first row is outlined", differing.all { it in row.y until row.y + row.height })
            assertEquals("Tabbing past selects nothing", 0, tree.selectionCount)
        }
    }

    fun testSpaceAndEnterActOnTheOutlinedRow() {
        press(untracked, KeyEvent.VK_SPACE)
        assertEquals(listOf("a.kt"), included)
        press(changed, KeyEvent.VK_ENTER)
        assertEquals(listOf("a.kt"), opened)
        changed.setSelectionRow(1)
        press(changed, KeyEvent.VK_ENTER)
        assertEquals("A selection is left alone", listOf("a.kt", "b.kt"), opened)
    }

    private fun pixels(tree: JTree): List<Int> {
        val image = BufferedImage(200, 100, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.setClip(0, 0, 200, 100)
        JComponent::class.java
            .getDeclaredMethod("paintComponent", java.awt.Graphics::class.java)
            .apply { isAccessible = true }
            .invoke(tree, g)
        g.dispose()
        return image.getRGB(0, 0, 200, 100, null, 0, 200).toList()
    }

    private fun press(
        tree: JTree,
        key: Int,
    ) {
        JComponent::class.java
            .getDeclaredMethod("processKeyEvent", KeyEvent::class.java)
            .apply { isAccessible = true }
            .invoke(tree, KeyEvent(tree, KeyEvent.KEY_PRESSED, 0L, 0, key, KeyEvent.CHAR_UNDEFINED))
    }

    private fun <T> withFocus(
        owner: Component,
        run: () -> T,
    ): T {
        val previous = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        KeyboardFocusManager.setCurrentKeyboardFocusManager(
            object : DefaultKeyboardFocusManager() {
                override fun getFocusOwner() = owner
            },
        )
        return try {
            run()
        } finally {
            KeyboardFocusManager.setCurrentKeyboardFocusManager(previous)
        }
    }
}
