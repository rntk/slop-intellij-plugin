package dev.insight.review.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.ui.Splitter
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.SimpleColoredComponent
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.insight.review.safety.SafetyRun
import dev.insight.review.safety.SafetySource
import dev.insight.review.safety.scanner.BUILT_IN_SCANNERS
import dev.insight.review.safety.scanner.ScannerConfig
import dev.insight.review.safety.scanner.ScannerResult

@Suppress("ktlint:standard:function-naming")
class SafetyScannersPageTest : BasePlatformTestCase() {
    private val own = ScannerConfig(id = "own", name = "Mine", enabled = true, executable = "mine", arguments = listOf("{dir}"))

    private fun session() = SafetyFakeSession(project).apply { scanners = listOf(own) + BUILT_IN_SCANNERS }

    private fun page(
        session: SafetySession,
        edit: (String, ScannerForm, Collection<String>) -> ScannerForm? = { _, _, _ -> null },
    ) = SafetyScannersPage(session, testRootDisposable, edit, confirmRemove = { true })

    private fun result(
        scanner: ScannerConfig,
        failure: String?,
    ) = ScannerResult(scanner, SafetyRun(SafetySource.SCANNER), failure = failure)

    fun `test a narrow page stacks the list over the details and a wide one does not`() {
        val page = page(session())
        val list = scrollPaneOf(page.list)
        val splitter = list.parent as Splitter

        layOut(page.component, 430, 760)
        assertTrue(splitter.orientation)
        assertTrue(list.height >= JBUI.scale(100))
        assertTrue(splitter.secondComponent.height >= JBUI.scale(160))

        layOut(page.component, 1100, 700)
        assertFalse(splitter.orientation)
        assertTrue(list.width >= JBUI.scale(200))
        assertTrue(splitter.secondComponent.width >= JBUI.scale(200))
    }

    fun `test names line up whether or not a row has a result icon`() {
        val session = session()
        session.scannerResults["own"] = result(own, "Mine failed with exit code 2")
        val page = page(session)

        val offsets =
            (0..1).map { row ->
                val value = page.list.model.getElementAt(row)
                val cell = page.list.cellRenderer.getListCellRendererComponent(page.list, value, row, false, false)
                UIUtil
                    .uiTraverser(cell)
                    .filter(SimpleColoredComponent::class.java)
                    .first()
                    ?.icon
                    ?.iconWidth
            }

        assertEquals(List(2) { AllIcons.General.Error.iconWidth }, offsets)
    }

    fun `test a failed scanner reads differently from one without findings`() {
        val session = session()
        val page = page(session)
        session.scannerResults["own"] = result(own, "Mine failed with exit code 2")
        session.fireChanged()
        assertTrue(page.details.text.startsWith("Failed: Mine failed with exit code 2"))
        assertTrue(page.findingSummary.text.contains("not checked"))

        session.scannerResults["own"] = result(own, null)
        session.fireChanged()
        assertTrue(page.details.text.startsWith("0 findings"))
        assertTrue(page.findingSummary.text.contains("does not prove"))
    }

    fun `test selection survives updates and run covers only the chosen scanner`() {
        val session = session()
        val page = page(session)
        page.list.selectedIndex = 2
        val chosen = page.list.selectedValue.id

        session.scanners = session.scanners.reversed()
        session.fireChanged()

        assertEquals(chosen, page.list.selectedValue.id)
        page.runButton.doClick()
        assertEquals("runScanners [$chosen]", session.calls.last())
    }

    fun `test edit saves the new fields under the same id`() {
        val session = session()
        var others: Collection<String> = emptyList()
        val page =
            page(session) { _, form, names ->
                others = names
                form.copy(name = "Renamed", timeoutSeconds = "9")
            }

        page.editButton.doClick()

        assertEquals(own.copy(name = "Renamed", timeoutSeconds = 9), session.scanners.first())
        assertFalse("Mine" in others)
    }

    fun `test built-ins are reset and keep whether they are on`() {
        val session = session()
        val builtIn = BUILT_IN_SCANNERS.first()
        session.scanners = listOf(builtIn.copy(enabled = true, timeoutSeconds = 1))
        val page = page(session)

        assertEquals("Reset to default", page.removeButton.text)
        page.removeButton.doClick()

        assertEquals(listOf(builtIn.copy(enabled = true)), session.scanners)
        assertFalse(page.removeButton.isEnabled)
    }

    fun `test own scanners are removed`() {
        val session = session()
        val page = page(session)

        assertEquals("Remove", page.removeButton.text)
        page.removeButton.doClick()

        assertFalse(session.scanners.any { it.id == "own" })
    }

    fun `test dialog validates and previews`() {
        val dialog = SafetyScannerDialog(project, "Edit", ScannerForm.of(own), listOf("Semgrep"))
        try {
            assertNull(dialog.doValidate())
            dialog.argumentsField.text = "-x\n{dir}"
            assertEquals("mine -x {dir}", dialog.preview.text)
            dialog.nameField.text = "Semgrep"
            assertSame(dialog.nameField, dialog.doValidate()?.component)
        } finally {
            Disposer.dispose(dialog.disposable)
        }
    }
}
