package dev.insight.review.wall

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.runInEdtAndWait
import dev.insight.diff.DiffsWallContent
import dev.insight.diff.DiffsWallView
import dev.insight.diff.ReviewFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test
import java.awt.Container
import javax.swing.JMenuItem
import javax.swing.JScrollPane

class WallTextLinkNavigationTest {
    companion object {
        @ClassRule
        @JvmField
        val application = ApplicationRule()
    }

    @Test
    fun `link to unloaded scope file loads only that card without making it removable`() =
        runInEdtAndWait {
            val files =
                (0 until 5).map { i ->
                    val path = "src/F$i.kt"
                    ReviewFile(
                        path = path,
                        absolutePath = "/repo/$path",
                        previousPath = null,
                        status = "modified",
                        patch = "@@ -1,2 +1,2 @@\n fun f$i() = 1\n-fun target$i() = 0\n+fun target$i() = $i\n",
                        fingerprint = "fp$i",
                    )
                }
            val wall = DiffsWallView({ _, _ -> }, {}, allFiles = { files }, loadChunk = 2)
            try {
                wall.show(DiffsWallContent(WallScope(null, "All changes"), files))
                val pane = JScrollPane(wall.card)
                pane.setSize(1400, 900)
                layoutTree(pane)
                assertEquals(listOf("src/F0.kt", "src/F1.kt"), wall.view.blocks.map { it.block.path })
                assertEquals(3, wall.view.remainingFilesCount)

                wall.view.textNavigator("src/F0.kt").openFile("src/F4.kt", files.last().absolutePath, 2..2, null)
                layoutTree(pane)

                assertEquals(listOf("src/F0.kt", "src/F1.kt", "src/F4.kt"), wall.view.blocks.map { it.block.path })
                assertEquals(2, wall.view.remainingFilesCount)
                val loaded = wall.view.blocks.single { it.block.path == "src/F4.kt" }
                assertTrue(loaded.active)
                assertEquals(setOf(3), loaded.highlightedRows())
                assertFalse(
                    loaded
                        .buildMenu()
                        .components
                        .filterIsInstance<JMenuItem>()
                        .any { it.text == "Remove from Wall" },
                )
            } finally {
                Disposer.dispose(wall)
            }
        }

    private fun layoutTree(component: Container) {
        component.doLayout()
        component.components.filterIsInstance<Container>().forEach(::layoutTree)
    }
}
