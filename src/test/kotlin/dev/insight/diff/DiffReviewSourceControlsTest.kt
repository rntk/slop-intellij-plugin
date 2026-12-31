package dev.insight.diff

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.testing.descendants
import javax.swing.JComboBox

@Suppress("ktlint:standard:function-naming")
class DiffReviewSourceControlsTest : BasePlatformTestCase() {
    fun `test repository controls default to current root and preserve explicit selection on reload`() {
        val controls = DiffReviewSourceControls()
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

    fun `test diff source controls draft comparisons and preserve typed commit expressions`() {
        val controls = DiffReviewSourceControls()
        controls.setRepositories(listOf(ReviewRepository("/repo", listOf("HEAD", "main", "origin/topic"))))
        val combos = descendants(controls).filterIsInstance<JComboBox<*>>().associateBy { it.name }
        val base = combos.getValue("diffBase")
        val target = combos.getValue("diffTarget")
        controls.mode = ReviewDiffMode.REVISIONS
        base.editor.item = "HEAD~3"
        target.editor.item = "origin/topic"
        assertEquals(ReviewDiffRequest(ReviewDiffMode.REVISIONS, "/repo", "HEAD~3", "origin/topic"), controls.draft().validated())
        // Refreshing the suggestions must retain a manually entered commit expression.
        controls.setRepositories(listOf(ReviewRepository("/repo", listOf("HEAD", "main"))))
        assertEquals("HEAD~3", base.editor.item)
        controls.mode = ReviewDiffMode.LOCAL
        assertEquals(ReviewDiffRequest(), controls.draft().validated())
    }

    fun `test swapRevisions exchanges base and target and notifies once`() {
        var edits = 0
        val controls = DiffReviewSourceControls(onEdit = { edits++ })
        controls.setRepositories(listOf(ReviewRepository("/repo", listOf("HEAD", "HEAD^", "main", "topic"))))
        controls.mode = ReviewDiffMode.REVISIONS
        edits = 0
        controls.showRevisions("HEAD", "HEAD~2")
        assertEquals("showRevisions must not fire onEdit", 0, edits)
        controls.swapRevisions()
        assertEquals(1, edits)
        val draft = controls.draft().validated()
        assertEquals("HEAD~2", draft.base)
        assertEquals("HEAD", draft.target)
    }
}
