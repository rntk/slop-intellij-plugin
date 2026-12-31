package dev.insight.review.ui

import com.google.gson.JsonParser
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.ui.TestInputDialog
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.UIUtil
import dev.insight.codereview.codeFile
import dev.insight.review.safety.SafetyCoverage
import dev.insight.review.safety.SafetyDismissal
import dev.insight.review.safety.SafetyEvidence
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySeverity
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.keyFindings
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.testing.descendants
import dev.insight.ui.firstItem
import java.awt.Container
import java.awt.Point
import java.awt.datatransfer.DataFlavor
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import javax.swing.AbstractButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.KeyStroke

@Suppress("ktlint:standard:function-naming")
class SafetyFindingsPageTest : BasePlatformTestCase() {
    private lateinit var session: SafetyFakeSession
    private lateinit var page: SafetyFindingsPage

    private fun open(isDiff: Boolean = false) {
        session = SafetyFakeSession(project, isDiff)
        page = SafetyFindingsPage(session, testRootDisposable)
    }

    /** Sets the findings and waits for the coalesced update. */
    private fun show(vararg titles: String) {
        session.show(*titles.map { safetyFinding(it) }.toTypedArray())
        waitForUpdate { shownTitles().toSet() == titles.toSet() }
    }

    private fun waitForUpdate(done: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("The page should update", done, 10)

    private fun rows() = (0 until page.list.model.size).map { page.list.model.getElementAt(it) }

    private fun shownTitles() = rows().filterIsInstance<SafetyFindingRow>().map { it.title }

    private fun selectedTitles() = page.selectedItems().map { it.finding.title }

    private fun select(vararg titles: String) {
        page.list.selectedIndices =
            rows()
                .withIndex()
                .filter { (it.value as? SafetyFindingRow)?.title in titles }
                .map { it.index }
                .toIntArray()
    }

    private fun press(
        code: Int,
        modifiers: Int = 0,
    ) {
        val id = page.list.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(code, modifiers))
        page.list.actionMap
            .get(id)
            .actionPerformed(java.awt.event.ActionEvent(page.list, 0, ""))
    }

    private inline fun <reified T> named(name: String): T = descendants(page.component).first { it.name == name && it is T } as T

    private fun layout(
        width: Int = 1100,
        height: Int = 500,
    ) {
        page.component.setSize(width, height)

        fun lay(container: Container) {
            container.doLayout()
            container.components.filterIsInstance<Container>().forEach(::lay)
        }
        repeat(3) { lay(page.component) }
    }

    fun `test new findings keep the selection, the place and folded groups`() {
        open()
        val low = (1..60).map { safetyFinding("low $it", line = it, severity = SafetySeverity.LOW) }
        val info = safetyFinding("info", severity = SafetySeverity.INFO)
        session.show(*low.toTypedArray(), info)
        waitForUpdate { shownTitles().size == 61 }
        page.list.selectedIndex = rows().indexOfFirst { (it as? SafetyGroupRow)?.label == "Info" }
        press(KeyEvent.VK_LEFT)
        select("low 40")
        layout()
        val viewport = (UIUtil.getParentOfType(JBScrollPane::class.java, page.list) as JBScrollPane).viewport
        val rowHeight = page.list.fixedCellHeight
        viewport.viewPosition = Point(0, rowHeight * 35 + 3)

        session.show(*low.toTypedArray(), info, *(1..5).map { safetyFinding("new $it", severity = SafetySeverity.CRITICAL) }.toTypedArray())
        waitForUpdate { shownTitles().size == 65 }

        assertEquals(listOf("low 40"), selectedTitles())
        assertFalse(rows().filterIsInstance<SafetyGroupRow>().single { it.label == "Info" }.expanded)
        // Five findings and their header came in above.
        assertEquals(rowHeight * 41 + 3, viewport.viewPosition.y)
    }

    fun `test dismissing selects the next finding and reopening brings it back`() {
        open()
        show("a", "b", "c", "d")
        select("b", "c")
        press(KeyEvent.VK_DELETE)
        assertEquals(listOf("a", "d"), shownTitles())
        assertEquals(listOf("d"), selectedTitles())
        press(KeyEvent.VK_BACK_SPACE)
        assertEquals("above when there is none below", listOf("a"), selectedTitles())

        page.triageMenu().click("Dismissed")
        assertEquals(listOf("b", "c", "d"), shownTitles())
        select("c")
        named<AbstractButton>("safety-reopen").doClick()
        assertEquals(listOf("b", "d"), shownTitles())
        assertEquals(2, session.dismissals.size)
    }

    fun `test dismissing moves on when dismissed findings stay in the list`() {
        open()
        show("a", "b", "c")
        page.triageMenu().click("All")
        select("a")
        press(KeyEvent.VK_DELETE)
        assertEquals(listOf("a", "b", "c"), shownTitles())
        assertEquals(listOf("b"), selectedTitles())
    }

    fun `test a dismissal can have a reason, and cancelling it does nothing`() {
        open()
        show("a", "b")
        select("a")
        try {
            TestDialogManager.setTestInputDialog(TestInputDialog { null })
            named<AbstractButton>("safety-dismiss-reason").doClick()
            assertTrue(session.dismissals.isEmpty())
            TestDialogManager.setTestInputDialog(TestInputDialog { " test data " })
            named<AbstractButton>("safety-dismiss-reason").doClick()
        } finally {
            TestDialogManager.setTestInputDialog(TestInputDialog.DEFAULT)
        }
        assertEquals(
            "test data",
            session.dismissals.values
                .single()
                .reason,
        )
    }

    fun `test enter opens the finding and keys are bound to the list only`() {
        open()
        show("a", "b")
        select("b")
        press(KeyEvent.VK_ENTER)
        assertEquals("open src/A.kt:1", session.calls.last())
        val search = page.searchField.textEditor
        assertFalse(
            search.actionMap
                .allKeys()
                .orEmpty()
                .any { it.toString().startsWith("safety.") },
        )
        assertNull(
            page.component.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0)),
        )
    }

    fun `test a selected finding or group offers its files to the context picker`() {
        open()
        for (path in listOf("a.kt", "b.kt", "c.kt")) session.evidence[path] = checkNotNull(SafetyEvidence.of(codeFile(path, "x\n")))
        session.show(
            safetyFinding("a", "a.kt"),
            safetyFinding("b", "b.kt"),
            safetyFinding("c", "c.kt", severity = SafetySeverity.LOW),
            safetyFinding("gone", "gone.kt"),
        )
        waitForUpdate { shownTitles().size == 4 }

        fun paths() = page.selectedPlaces().map { it.file.path }

        fun offersContext() = page.contextMenu().components.any { it.name == "summary-action:Context" }
        select("b")
        assertEquals(listOf("b.kt"), paths())
        assertTrue(offersContext())
        page.list.selectedIndex = rows().indexOfFirst { it is SafetyGroupRow }
        press(KeyEvent.VK_LEFT)
        assertEquals("A folded group stands for its findings", listOf("a.kt", "b.kt"), paths())
        press(KeyEvent.VK_RIGHT)
        select("gone")
        assertFalse("The file left the review", offersContext())
    }

    fun `test files chosen in another view narrow the list until they are cleared`() {
        open()
        session.show(safetyFinding("a", "src/a.kt"), safetyFinding("b", "src/b.kt"))
        waitForUpdate { shownTitles().size == 2 }
        val button = named<AbstractButton>("safety-filter-files")
        assertFalse(button.isVisible)
        session.showFiles(SafetyFileScope("src/b.kt", setOf("src/b.kt")))
        waitForUpdate { shownTitles() == listOf("b") }
        assertTrue(button.isVisible)
        assertEquals("Files: b.kt", button.text)
        button.doClick()
        assertEquals(listOf("a", "b"), shownTitles())
        assertFalse(button.isVisible)

        session.showFiles(SafetyFileScope("src/c.kt", setOf("src/c.kt")))
        waitForUpdate { shownTitles().isEmpty() }
        descendants(page.component).filterIsInstance<AbstractButton>().single { it.text == "Clear filters" }.doClick()
        assertEquals(listOf("a", "b"), shownTitles())
        assertNull(session.fileScope)
    }

    fun `test search and severity narrow the list and can be cleared`() {
        open()
        session.show(safetyFinding("alpha"), safetyFinding("beta", severity = SafetySeverity.LOW))
        waitForUpdate { shownTitles().size == 2 }
        page.severityMenu().click("Low")
        assertEquals(listOf("alpha"), shownTitles())
        page.searchField.text = "zzz"
        waitForUpdate { shownTitles().isEmpty() }
        assertTrue(descendants(page.component).any { it.name == "safety-findings-empty" })
        val clear = descendants(page.component).filterIsInstance<AbstractButton>().single { it.text == "Clear filters" }
        assertTrue(clear.isVisible)
        assertSame(clear, page.component.firstItem())
        clear.doClick()
        assertEquals(listOf("alpha", "beta"), shownTitles())
        assertEquals("", page.searchField.text)
        assertSame(page.list, page.component.firstItem())
    }

    fun `test an empty list says what ran and offers only what can run`() {
        open()
        val buttons = descendants(page.component).filterIsInstance<AbstractButton>().filter { it.isVisible }.map { it.text }
        assertTrue(buttons.toString(), "Run LLM scan" in buttons)
        assertFalse(buttons.toString(), "Run scanners" in buttons || "Run checks" in buttons)
        session.scanners = listOf(ScannerConfig("trivy", "trivy", enabled = true, executable = "trivy"))
        session.checkQuestions = listOf("Is it?")
        session.runs[SafetySource.LLM] = SafetyRun(SafetySource.LLM, coverage = listOf(SafetyCoverage("a", 1, listOf(1..1))))
        session.fireChanged()
        val text = named<JComponent>("safety-findings-empty-text") as javax.swing.JTextArea
        waitForUpdate { "LLM scan: ran, nothing reported" in text.text }
        val after = descendants(page.component).filterIsInstance<AbstractButton>().filter { it.isVisible }
        assertFalse(after.any { it.text == "Run LLM scan" })
        after.single { it.text == "Run scanners" }.doClick()
        after.single { it.text == "Run checks" }.doClick()
        assertEquals(listOf("runScanners null", "runChecks [Is it?]"), session.calls)
    }

    fun `test the empty list links to the page of each check`() {
        open()
        for (target in listOf("SCANNERS", "LLM_SCAN", "CHECKS")) {
            UIUtil.findComponentsOfType(page.component, ActionLink::class.java).single { it.name == "safety-open-$target" }.doClick()
        }
        assertEquals(listOf("openPage SCANNERS", "openPage LLM_SCAN", "openPage CHECKS"), session.calls)
    }

    fun `test copying takes the filter or several selected findings and admits what did not run`() {
        open()
        session.scanners = listOf(ScannerConfig("trivy", "trivy", enabled = true, executable = "trivy"))
        session.runs[SafetySource.LLM] =
            SafetyRun(SafetySource.LLM, coverage = listOf(SafetyCoverage("x.kt", 2, listOf(1..1), missing = listOf(2..2))))
        show("a", "b", "c")
        page.searchField.text = "Detail"
        val all = JsonParser.parseString(copied("Copy as JSON")).asJsonObject
        assertEquals(3, all["exportedFindings"].asInt)
        val gaps = all["notChecked"].asJsonArray.map { it.asString }
        assertTrue(gaps.toString(), gaps.any { it.startsWith("trivy") } && gaps.any { "x.kt" in it } && gaps.any { it.startsWith("Check") })

        select("a", "c")
        assertEquals("Exports the 2 selected findings", (page.exportMenu().components.first() as JMenuItem).text)
        val some = JsonParser.parseString(copied("Copy as JSON")).asJsonObject
        assertEquals(2, some["exportedFindings"].asInt)
        assertEquals(3, some["totalFindings"].asInt)
    }

    fun `test secrets are exported only when ticked, and only once`() {
        open()
        val secret = "AKIA1234567890ABCDEF"
        session.show(safetyFinding("aws secret").copy(excerpt = "key = $secret"))
        waitForUpdate { shownTitles().size == 1 }
        assertFalse(secret in copied("Copy as Markdown"))
        page
            .exportMenu()
            .components
            .filterIsInstance<JCheckBoxMenuItem>()
            .single()
            .also { assertFalse(it.isSelected) }
            .doClick()
        assertTrue(secret in copied("Copy as Markdown"))
        assertFalse(secret in copied("Copy as Markdown"))
    }

    fun `test titles that look like HTML are shown literally`() {
        open()
        val title = "<html><b>bold</b><img src='http://example.com/x.png'>"
        session.show(safetyFinding(title, path = "<html><i>p"))
        waitForUpdate { shownTitles() == listOf(title) }
        val text = page.details.text
        assertTrue(text.text, text.text.startsWith(title))
        assertEquals("text/plain", text.contentType)
        assertNull(page.details.locationLink.getClientProperty("html"))
        assertEquals("<html><i>p:1", page.details.locationLink.text)
        layout()
        val image = UIUtil.createImage(page.component, 1100, 500, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        page.component.paint(graphics)
        graphics.dispose()
    }

    fun `test details mark the cited lines and warn when they were not sent`() {
        open()
        session.evidence["src/A.kt"] = checkNotNull(SafetyEvidence.of(codeFile("src/A.kt", "one\ntwo\nthree\n")))
        session.show(safetyFinding("a", line = 2, source = SafetySource.LLM).copy(citedLinesSent = false))
        waitForUpdate { page.details.source.editor != null }
        assertEquals(listOf(2..2), page.details.source.marked(SafetyRowMark.CITED))
        val highlighted =
            page.details.source.editor!!
                .markupModel.allHighlighters
                .single()
        assertEquals(
            "two",
            page.details.source.editor!!
                .document.charsSequence
                .substring(highlighted.startOffset, highlighted.endOffset),
        )
        assertTrue(
            page.details.source.editor!!
                .isViewer,
        )
        assertTrue("not sent to the model" in page.details.text.text)
    }

    fun `test the header wraps when it is narrow and hides the diff filter in a code review`() {
        open()
        show("a")
        assertFalse(named<JComponent>("safety-filter-changed").isVisible)
        layout(1100)
        val header = named<JComponent>("safety-findings-header")
        val wide = header.height
        layout(360)
        assertTrue("${header.height} > $wide", header.height > wide)
        assertTrue(header.components.filter { it.isVisible }.all { it.x >= 0 && it.x + it.width <= header.width })
        assertTrue(header.components.filter { it.isVisible }.all { it.width > 0 && it.y + it.height <= header.height })
    }

    fun `test ten thousand findings update quickly`() {
        open()
        val findings = (1..10_000).map { safetyFinding("finding $it", "src/F${it % 500}.kt", it, SafetySeverity.entries[it % 6]) }
        session.findings = keyFindings(findings)
        session.dismissals[session.findings[3].key] = SafetyDismissal(null, 1)
        session.fireChanged()
        waitForUpdate { shownTitles().size == 9_999 }
        page.list.selectionModel.setSelectionInterval(5_000, 5_000)
        val started = System.nanoTime()
        page.orderMenu().click("By file")
        layout()
        val image = UIUtil.createImage(page.component, 1100, 500, BufferedImage.TYPE_INT_ARGB)
        image.createGraphics().let {
            page.component.paint(it)
            it.dispose()
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        println("10,000 findings: regroup, lay out and paint in $millis ms")
        assertTrue("took $millis ms", millis < 2_000)
        assertEquals(1, page.selectedItems().size)
    }

    private fun JPopupMenu.click(text: String) = components.filterIsInstance<AbstractButton>().first { it.text.startsWith(text) }.doClick()

    private fun copied(item: String): String {
        CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(""))
        page.exportMenu().click(item)
        var text = ""
        waitForUpdate {
            text = CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor).orEmpty()
            text.isNotEmpty()
        }
        return text
    }
}
