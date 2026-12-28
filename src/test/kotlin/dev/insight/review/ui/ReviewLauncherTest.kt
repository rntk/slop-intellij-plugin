package dev.insight.review.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.review.ReviewPipeline
import dev.insight.review.ReviewVocabulary
import dev.insight.settings.PreferenceKeys
import dev.insight.testing.selfAndDescendants
import java.awt.event.ActionEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.KeyStroke

class ReviewLauncherTest : BasePlatformTestCase() {
    private val launcher get() = ReviewLauncher.getInstance(project)
    private val manager get() = FileEditorManager.getInstance(project)
    private val diffSources = FakeStartSources("diff")
    private val codeSources = FakeStartSources("code")
    private val diffStatus = JLabel("3 files")
    private val started = mutableListOf<String>()
    private lateinit var diff: ReviewStartScreen
    private lateinit var code: ReviewStartScreen

    override fun setUp() {
        super.setUp()
        PropertiesComponent.getInstance(project).unsetValue(PreferenceKeys.START_SOURCE)
        diff = startScreen(project, ReviewVocabulary.DIFF, ReviewPipeline.diff, diffSources, diffStatus) { started += "diff" }
        code = startScreen(project, ReviewVocabulary.CODE, sources = codeSources) { started += "code" }
        diff.open()
    }

    override fun tearDown() {
        try {
            Disposer.dispose(diff)
            Disposer.dispose(code)
            PropertiesComponent.getInstance(project).unsetValue(PreferenceKeys.START_SOURCE)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    fun testOneListOffersTheSourcesOfBothReviewsAndTheTools() {
        assertSame(launcher.file, diff.file)
        assertSame(launcher.file, code.file)
        assertEquals("Review: Start", launcher.file.name)
        assertEquals(listOf("diff-one", "diff-two", "code-one", "code-two"), launcher.sourceButtons.keys.toList())
        assertEquals("diff-one", picked())
        assertTrue("The current source shows what it holds", labels().contains("3 files"))
        diffStatus.text = "4 files"
        assertTrue(labels().contains("4 files"))
        assertEquals(listOf("Report viewer", "Canvas sessions", "API logs"), launcher.toolTiles.map { it.title })
    }

    fun testThePickedSourceDecidesWhichReviewStartsAndIsAppliedOnlyThen() {
        pick("diff-two")
        pick("code-two")
        assertEquals("Browsing the sources applies none", 0, diffSources.applications + codeSources.applications)
        assertEquals("code-two", codeSources.shown.id)
        assertShows(codeSources.fields)
        assertFalse(diffSources.fields.parent.isVisible)

        launcher.startButton.doClick()
        assertEquals(listOf("code"), started)
        assertEquals("code-two", codeSources.applied.id)
        assertEquals("diff-one", diffSources.applied.id)
        assertFalse("Starting closes the Start page", manager.isFileOpen(launcher.file))
        assertEquals("code-two", PropertiesComponent.getInstance(project).getValue(PreferenceKeys.START_SOURCE))
    }

    fun testASourceToCorrectKeepsTheStartPageOpen() {
        pick("code-two")
        codeSources.problem = "Choose a folder"
        launcher.startButton.doClick()
        assertTrue(started.isEmpty())
        assertTrue(manager.isFileOpen(launcher.file))
        assertTrue(launcher.problem.isVisible)
        assertEquals("Choose a folder", launcher.problem.text)
        pick("diff-one")
        assertFalse(launcher.problem.isVisible)
    }

    fun testTheRightColumnFollowsThePickedSource() {
        assertShows(diff.page)
        pick("diff-two")
        assertShows(diff.page)
        assertEquals("diff-two", diffSources.shown.id)
        assertEquals("diff-one", diffSources.applied.id)
        assertTrue("The listed files show beside their source", labels().contains("Hint of one"))

        pick("code-one")
        assertShows(code.page)
        assertFalse(selfAndDescendants(launcher.page).contains(diff.page))
        diff.open()
        assertEquals("A review's source tile picks its current source", "diff-one", picked())
        assertShows(diff.page)
    }

    fun testASourceThatCannotBeListedSaysWhyInsteadOfItsFiles() {
        codeSources.problem = "Choose a folder"
        pick("code-two")
        assertShows(code.notice)
        assertEquals("Choose a folder", code.notice.text)
        assertFalse("Nothing is wrong until the review starts", launcher.problem.isVisible)

        codeSources.problem = null
        launcher.inputsChanged()
        PlatformTestUtil.waitWithEventsDispatching("Edited inputs should list the files", { !code.notice.isVisible }, 10)
        assertEquals("code-two", codeSources.shown.id)
    }

    fun testASourceChosenInTheRightColumnIsPickedInTheList() {
        pick("code-one")
        codeSources.previewed = codeSources.options.last()
        launcher.followSource(codeSources)
        assertEquals("code-two", picked())
        diffSources.previewed = diffSources.options.last()
        launcher.followSource(diffSources)
        assertEquals("The other review keeps its place", "code-two", picked())
    }

    fun testKeysMoveThroughTheSourcesAndStart() {
        press("DOWN")
        press("DOWN")
        assertEquals("code-one", picked())
        press("UP")
        assertEquals("diff-two", picked())
        press("ENTER")
        assertEquals(listOf("diff"), started)
        assertEquals("diff-two", diffSources.applied.id)
    }

    fun testDetachedReviewLeavesTheList() {
        Disposer.dispose(diff)
        assertEquals(listOf("code-one", "code-two"), launcher.sourceButtons.keys.toList())
        assertEquals("code-one", picked())
        assertTrue(manager.isFileOpen(launcher.file))
        Disposer.dispose(code)
        assertFalse("The Start page closes with its last review", manager.isFileOpen(launcher.file))
    }

    private fun picked() =
        launcher.sourceButtons.entries
            .single { it.value.isSelected }
            .key

    private fun pick(id: String) = launcher.sourceButtons.getValue(id).doClick()

    private fun labels() = selfAndDescendants(launcher.page).filterIsInstance<JLabel>().map { it.text }

    private fun assertShows(component: JComponent) {
        assertTrue(selfAndDescendants(launcher.page).contains(component))
        assertTrue(generateSequence<java.awt.Component>(component) { it.parent }.takeWhile { it !== launcher.page }.all { it.isVisible })
    }

    private fun press(key: String) {
        val button = launcher.sourceButtons.getValue(picked())
        val name = button.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(key))
        button.actionMap.get(name).actionPerformed(ActionEvent(button, ActionEvent.ACTION_PERFORMED, key))
    }
}
