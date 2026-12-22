package dev.insight.review.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.insight.codereview.CodeReviewWorkspace
import dev.insight.codereview.codeFile
import dev.insight.codereview.codeSnapshot
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JLabel

class ReportViewerLoadingTest : BasePlatformTestCase() {
    private lateinit var tab: CodeReviewWorkspace

    override fun setUp() {
        super.setUp()
        tab = CodeReviewWorkspace(project, { emptyList() }, { _, _ -> })
        tab.update(codeSnapshot(codeFile("src/A.kt", "fun a() = 1\n")))
        tab.openReportViewer()
    }

    override fun tearDown() {
        try {
            Disposer.dispose(tab)
        } finally {
            super.tearDown()
        }
    }

    private fun descendants(container: Container): List<Component> =
        container.components.flatMap { listOf(it) + ((it as? Container)?.let(::descendants) ?: emptyList()) }

    private fun shownHtml(): String =
        tab.canvas.reportViewerBuilder.view.rendered
            ?.html
            .orEmpty()

    private fun await(
        message: String,
        condition: () -> Boolean,
    ) = PlatformTestUtil.waitWithEventsDispatching(message, condition, 20)

    fun testAMissingReportShowsWhyAndGoesBackToTheFileList() {
        val builder = tab.canvas.reportViewerBuilder

        builder.openProjectFile("reports/gone.md")
        await("The failure should show") { builder.view.errorMessage != null }

        assertEquals("Cannot find reports/gone.md in the project", builder.view.errorMessage)
        assertFalse(builder.view.loading)
        assertNull(builder.view.rendered)
        assertTrue(descendants(tab.canvas).filterIsInstance<JLabel>().any { it.text == builder.view.errorMessage })

        descendants(tab.canvas).filterIsInstance<JButton>().single { it.text == "Back to file list" }.doClick()

        assertNull(builder.view.source)
        assertNull(builder.view.errorMessage)
    }

    fun testAFileOutsideTheProjectIsReadUnderItsName() {
        val builder = tab.canvas.reportViewerBuilder

        builder.openVirtualFile(LightVirtualFile("outside.log", "first\nsecond\n"))
        await("The file should render") { builder.view.rendered != null && !builder.view.loading }

        assertEquals("outside.log", builder.view.source?.label)
        assertEquals("first\nsecond\n", builder.view.rawContent)
        assertNull(builder.view.errorMessage)
    }

    fun testPastedTextIsShownAsTheCurrentReport() {
        val builder = tab.canvas.reportViewerBuilder

        builder.loadPastedText("# Heading\n\nBody", "Notes")
        await("The text should render") { builder.view.rendered != null && !builder.view.loading }

        assertEquals("Notes", builder.view.source?.label)
        assertEquals("# Heading\n\nBody", builder.view.rawContent)
        assertTrue(builder.view.rendered!!.html, "<h1" in builder.view.rendered!!.html)

        builder.setRawTextMode(true)
        await("The raw text should render") { "class=\"raw-text\"" in shownHtml() }

        assertTrue(shownHtml(), "# Heading" in shownHtml())
    }
}
