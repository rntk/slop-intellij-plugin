package dev.insight.links

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.ui.awt.RelativePoint
import dev.insight.ui.uiCoroutineScope
import kotlinx.coroutines.cancel
import java.awt.Point
import java.nio.file.Files
import javax.swing.JPanel

class SymbolLinkNavigatorPlatformTest : LightJavaCodeInsightFixtureTestCase() {
    private fun follow(name: String): Pair<List<String>, List<SymbolCandidate>> {
        val notices = mutableListOf<String>()
        val opened = mutableListOf<SymbolCandidate>()
        val scope = uiCoroutineScope(project)
        try {
            SymbolLinkNavigator.follow(
                project,
                scope,
                SymbolMention(0, name.length, name),
                SymbolHints(),
                at = { RelativePoint(JPanel(), Point()) },
                notice = { notices += it },
                open = { opened += it },
            )
            PlatformTestUtil.waitWithEventsDispatching("No outcome", { notices.isNotEmpty() || opened.isNotEmpty() }, 30)
        } finally {
            scope.cancel()
        }
        return notices to opened
    }

    fun testFollowingOpensTheOnlyDeclarationOrReportsAMiss() {
        myFixture.addFileToProject("Invoice.java", "class Invoice {}\n")
        val (notices, opened) = follow("Invoice")
        assertEquals(emptyList<String>(), notices)
        assertEquals("Invoice.java", opened.single().fileName)
        assertEquals(listOf("No declaration of Nothing found in project sources"), follow("Nothing").first)
    }

    fun testOpeningADeclarationShowsItsFileAtTheLine() {
        val file = Files.createTempFile("declaration", ".txt")
        try {
            Files.writeString(file, "one\ntwo\n")
            val candidate = SymbolCandidate("two", null, null, file.fileName.toString(), file.toString(), 2)
            val scope = uiCoroutineScope(project)
            val editors = FileEditorManager.getInstance(project)
            SymbolLinkNavigator.openDeclaration(project, candidate, scope)
            PlatformTestUtil.waitWithEventsDispatching("Not opened", { editors.openFiles.isNotEmpty() }, 30)
            scope.cancel()
            assertEquals(file.fileName.toString(), editors.openFiles.single().name)
            assertEquals(
                1,
                editors.selectedTextEditor!!
                    .caretModel.logicalPosition.line,
            )
            editors.closeFile(editors.openFiles.single())
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
