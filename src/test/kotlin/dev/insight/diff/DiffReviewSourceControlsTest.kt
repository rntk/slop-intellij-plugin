package dev.insight.diff

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.testing.descendants
import javax.swing.JButton
import javax.swing.JComboBox

@Suppress("ktlint:standard:function-naming")
class DiffReviewSourceControlsTest : BasePlatformTestCase() {
    fun `test repository controls default to current root and preserve explicit selection on reload`() {
        val controls = DiffReviewSourceControls { }
        val repositories = listOf(ReviewRepository("/other", listOf("HEAD")), ReviewRepository("/current", listOf("HEAD", "main")))
        controls.setRepositories(repositories, "/current")
        val combo = descendants(controls).filterIsInstance<JComboBox<*>>().single { it.name == "diffRepository" }
        assertEquals("/current", (combo.selectedItem as ReviewRepository).path)
        combo.selectedItem = repositories.first()
        controls.setRepositories(repositories, "/current")
        assertEquals("/other", (combo.selectedItem as ReviewRepository).path)
        controls.setRepositories(repositories.drop(1), "/current")
        assertEquals("/current", (combo.selectedItem as ReviewRepository).path)
    }

    fun `test diff source controls apply drafts and preserve typed commit expressions`() {
        var applied: ReviewDiffRequest? = null
        val controls = DiffReviewSourceControls { applied = it.validated() }
        controls.setRepositories(listOf(ReviewRepository("/repo", listOf("HEAD", "main", "origin/topic"))))
        val combos = descendants(controls).filterIsInstance<JComboBox<*>>().associateBy { it.name }
        val mode = combos.getValue("diffMode")
        val base = combos.getValue("diffBase")
        val target = combos.getValue("diffTarget")
        mode.selectedItem = ReviewDiffMode.REVISIONS
        base.editor.item = "HEAD~3"
        target.editor.item = "origin/topic"
        assertNull(applied)
        descendants(controls).filterIsInstance<JButton>().single { it.text == "Apply diff" }.doClick()
        assertEquals(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "HEAD~3", "origin/topic"), applied)
        // Refreshing the suggestions must retain a manually entered commit expression.
        controls.setRepositories(listOf(ReviewRepository("/repo", listOf("HEAD", "main"))))
        assertEquals("HEAD~3", base.editor.item)
        mode.selectedItem = ReviewDiffMode.LOCAL
        descendants(controls).filterIsInstance<JButton>().single { it.text == "Apply diff" }.doClick()
        assertEquals(ReviewDiffRequest(), applied)
    }
}
